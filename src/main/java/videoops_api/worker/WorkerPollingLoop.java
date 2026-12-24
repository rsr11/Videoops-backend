package videoops_api.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

@Component
@Profile("worker")
@ConditionalOnProperty(name = "videoops.worker.polling.enabled", havingValue = "true")
public class WorkerPollingLoop implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(WorkerPollingLoop.class);
    private final SqsWorkerReceiver receiver;
    private final WorkerJobProcessor processor;
    private final SqsWorkerVisibilityHeartbeat visibility;
    private final WorkerJobClaimService claims;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile Thread pollingThread;
    private SqsClient readinessClient;
    private String queueUrl;
    private boolean readinessEnabled;
    // Expiry sweep: on every received message, otherwise at most once per interval, so an empty queue
    // does not wake the database on every 20-second long poll.
    static final long DEFAULT_EXPIRY_SWEEP_INTERVAL_MS = 3_600_000L;
    private long expirySweepIntervalNanos = TimeUnit.MILLISECONDS.toNanos(DEFAULT_EXPIRY_SWEEP_INTERVAL_MS);
    LongSupplier nanoClock = System::nanoTime; // replaceable in tests
    private boolean swept;
    private long lastSweepNanos;

    @Autowired
    void configureExpirySweep(@Value("${videoops.worker.expiry-sweep-interval-ms:3600000}") long intervalMs) {
        if (intervalMs < 60_000L || intervalMs > 86_400_000L)
            throw new IllegalStateException("videoops.worker.expiry-sweep-interval-ms must be between 1 minute and 1 day");
        this.expirySweepIntervalNanos = TimeUnit.MILLISECONDS.toNanos(intervalMs);
    }

    // Fails jobs whose last attempt crashed or lost its lease. Called from the polling thread only.
    void sweepExpired(boolean messageArrived) {
        long now = nanoClock.getAsLong();
        if (messageArrived || !swept || now - lastSweepNanos >= expirySweepIntervalNanos) {
            claims.failExpiredExhausted();
            swept = true;
            lastSweepNanos = now;
        }
    }

    @Autowired
    void configureReadiness(SqsClient client,
                            @Value("${AWS_SQS_QUEUE_URL}") String queueUrl,
                            @Value("${videoops.worker.queue-readiness.enabled:${VIDEOOPS_WORKER_QUEUE_READINESS_ENABLED:false}}") boolean enabled) {
        this.readinessClient = client;
        this.queueUrl = queueUrl;
        this.readinessEnabled = enabled;
    }

    void checkQueueReadiness() {
        if (readinessEnabled) {
            readinessClient.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN));
        }
    }

    public WorkerPollingLoop(SqsWorkerReceiver receiver,
                             WorkerJobProcessor processor,
                             SqsWorkerVisibilityHeartbeat visibility,
                             WorkerJobClaimService claims) {
        this.receiver = receiver;
        this.processor = processor;
        this.visibility = visibility;
        this.claims = claims;
    }

    // One cycle, separately testable without activating a background thread.
    public void pollOnce() throws InterruptedException {
        // Propagate receive/validation failures to the loop's bounded backoff.
        Optional<ReceivedRenderJob> maybeMessage = receiver.receiveOne();
        // Only touch the database when there is work, or when the hourly sweep is due.
        sweepExpired(maybeMessage.isPresent());
        if (maybeMessage.isEmpty()) return;
        // A message received during shutdown will become visible again. Do not claim it.
        if (Thread.currentThread() == pollingThread && !running.get()) return;

        ReceivedRenderJob message = maybeMessage.get();
        boolean shouldDefer = false;
        try (SqsWorkerVisibilityHeartbeat.VisibilityHandle handle = visibility.start(message)) {
            boolean acknowledged = processor.process(message);
            handle.assertHealthy();
            shouldDefer = !acknowledged;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        } catch (IOException | RuntimeException error) {
            log.warn("Worker processing failed message_id={} error_type={}", message.messageId(), error.getClass().getSimpleName());
            shouldDefer = true;
        }
        // First stop the heartbeat, then update visibility. Otherwise a
        // concurrent heartbeat might override our retry/backoff delay.
        if (shouldDefer) defer(message);
    }

    private void defer(ReceivedRenderJob message) {
        try {
            int delay = claims.recommendedVisibilityDelay(message.payload().jobId());
            visibility.defer(message, delay);
        } catch (RuntimeException deferError) {
            // Do not delete the message. It will return after its current timeout.
            log.warn("Could not defer SQS message {} error_type={}", message.messageId(), deferError.getClass().getSimpleName());
        }
    }

    private void runLoop() {
        log.info("VideoOps worker polling enabled");
        PollFailureBackoff backoff = new PollFailureBackoff();
        boolean ready = false;
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    if (!ready) {
                        checkQueueReadiness();
                        if (readinessEnabled) log.info("Worker SQS queue readiness check passed");
                        ready = true;
                    }
                    if (!running.get()) break;
                    pollOnce();
                    if (backoff.failures() > 0) log.info("Worker polling recovered");
                    backoff.reset();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException error) {
                    ready = false;
                    long delay = backoff.nextDelayMillis();
                    String code = error instanceof SqsException sqs && sqs.awsErrorDetails() != null
                        ? sqs.awsErrorDetails().errorCode() : error.getClass().getSimpleName();
                    // No repeated stack traces or raw AWS response bodies.
                    log.warn("Worker poll failed code={} consecutive_failures={} retry_in_ms={}",
                        code, backoff.failures(), delay);
                    // Short sleeps allow a stop request to end backoff quickly.
                    try {
                        long end = System.nanoTime() + delay * 1_000_000L;
                        while (running.get() && System.nanoTime() < end) {
                            Thread.sleep(Math.min(250L, Math.max(1L, (end - System.nanoTime()) / 1_000_000L)));
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            running.set(false);
            log.info("VideoOps worker polling stopped");
        }
    }

    @Override
    public synchronized void start() {
        if (pollingThread != null && pollingThread.isAlive()) return;
        if (running.compareAndSet(false, true)) {
            pollingThread = new Thread(this::runLoop, "videoops-worker-poll");
            pollingThread.start();
        }
    }

    @Override
    public void stop() {
        running.set(false);
        Thread thread = pollingThread;
        // Stop accepting work; leave an in-flight job and its heartbeats running.
        if (thread != null) log.info("Worker drain requested");
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        Thread thread = pollingThread;
        if (thread == null || !thread.isAlive()) { callback.run(); return; }
        Thread.ofPlatform().daemon().name("videoops-worker-drain").start(() -> {
            try { thread.join(); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            finally { callback.run(); }
        });
    }

    @Override
    public boolean isRunning() { return running.get(); }
}