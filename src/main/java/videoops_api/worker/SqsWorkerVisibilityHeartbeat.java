package videoops_api.worker;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
@Profile("worker")
public class SqsWorkerVisibilityHeartbeat {
    private static final Logger log = LoggerFactory.getLogger(SqsWorkerVisibilityHeartbeat.class);
    private final SqsClient sqs;
    private final String queueUrl;
    private final ScheduledExecutorService scheduler;

    @Autowired
    public SqsWorkerVisibilityHeartbeat(SqsClient sqs,
                                        @Value("${AWS_SQS_QUEUE_URL}") String queueUrl) {
        this(sqs, queueUrl, Executors.newScheduledThreadPool(1, task -> {
            Thread t = new Thread(task, "videoops-sqs-visibility-heartbeat");
            t.setDaemon(true);
            return t;
        }));
    }

    // Package-private for deterministic Mockito tests.
    SqsWorkerVisibilityHeartbeat(SqsClient sqs, String queueUrl,
                                 ScheduledExecutorService scheduler) {
        this.sqs = Objects.requireNonNull(sqs);
        if (queueUrl == null || queueUrl.isBlank()) {
            throw new IllegalArgumentException("Queue URL is required");
        }
        this.queueUrl = queueUrl;
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    private void change(ReceivedRenderJob message, int seconds) {
        Objects.requireNonNull(message);
        if (message.receiptHandle() == null || message.receiptHandle().isBlank()) {
            throw new IllegalArgumentException("Missing SQS receipt handle");
        }
        if (seconds < 0 || seconds > 43_200) {
            throw new IllegalArgumentException("Invalid visibility timeout");
        }
        sqs.changeMessageVisibility(ChangeMessageVisibilityRequest.builder()
            .queueUrl(queueUrl)
            .receiptHandle(message.receiptHandle())
            .visibilityTimeout(seconds)
            .build());
    }

    public void defer(ReceivedRenderJob message, int seconds) {
        change(message, Math.max(0, Math.min(900, seconds)));
    }

    public VisibilityHandle start(ReceivedRenderJob message) {
        // Extend the initial 30-second receive visibility immediately,
        // BEFORE entering long-running processing.
        change(message, WorkerProcessingPolicy.INITIAL_VISIBILITY_SECONDS);
        ActiveVisibility handle = new ActiveVisibility(message);
        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
            handle::renew,
            WorkerProcessingPolicy.HEARTBEAT_INTERVAL_SECONDS,
            WorkerProcessingPolicy.HEARTBEAT_INTERVAL_SECONDS,
            TimeUnit.SECONDS);
        handle.setFuture(future);
        return handle;
    }

    public interface VisibilityHandle extends AutoCloseable {
        void assertHealthy();
        @Override void close();
    }

    private final class ActiveVisibility implements VisibilityHandle {
        private final ReceivedRenderJob message;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<RuntimeException> failure = new AtomicReference<>();
        private volatile ScheduledFuture<?> future;

        private ActiveVisibility(ReceivedRenderJob message) { this.message = message; }
        private void setFuture(ScheduledFuture<?> future) { this.future = future; }

        private void renew() {
            if (closed.get() || failure.get() != null) return;
            try {
                change(message, WorkerProcessingPolicy.INITIAL_VISIBILITY_SECONDS);
            } catch (RuntimeException error) {
                failure.compareAndSet(null,
                    new IllegalStateException("Lost SQS visibility for " + message.messageId(), error));
                log.error("SQS visibility extension failed for message {}", message.messageId(), error);
            }
        }

        @Override public void assertHealthy() {
            RuntimeException error = failure.get();
            if (error != null) throw error;
        }

        @Override public void close() {
            if (closed.compareAndSet(false, true) && future != null) {
                future.cancel(false);
            }
        }
    }

    @PreDestroy
    public void shutdown() { scheduler.shutdownNow(); }
}
