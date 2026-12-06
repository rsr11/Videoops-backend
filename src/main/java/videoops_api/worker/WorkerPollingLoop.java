package videoops_api.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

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
        claims.failExpiredExhausted();
        Optional<ReceivedRenderJob> maybeMessage;
        try {
            maybeMessage = receiver.receiveOne();
        } catch (RuntimeException error) {
            // Invalid JSON is left in SQS and eventually reaches the DLQ.
            log.error("SQS receive / message validation failed", error);
            return;
        }
        if (maybeMessage.isEmpty()) return;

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
            log.error("Worker processing failed for SQS message {}", message.messageId(), error);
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
            log.warn("Could not defer SQS message {}", message.messageId(), deferError);
        }
    }

    private void runLoop() {
        log.info("VideoOps worker polling enabled");
        try {
            while (running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    pollOnce();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException error) {
                    log.error("Worker polling cycle failed", error);
                    // Prevent a hot error loop if the database is unavailable.
                    try {
                        Thread.sleep(1000);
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
    public void start() {
        if (running.compareAndSet(false, true)) {
            pollingThread = new Thread(this::runLoop, "videoops-worker-poll");
            pollingThread.start();
        }
    }

    @Override
    public void stop() {
        running.set(false);
        Thread thread = pollingThread;
        if (thread != null) thread.interrupt();
    }

    @Override
    public void stop(Runnable callback) {
        stop();
        callback.run();
    }

    @Override
    public boolean isRunning() { return running.get(); }
}
