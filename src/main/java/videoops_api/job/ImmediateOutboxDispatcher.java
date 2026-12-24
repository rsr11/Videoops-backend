package videoops_api.job;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Publishes a new job's outbox event to SQS straight after its transaction commits, on a background thread,
 * so a conversion starts within a second and the outbox poll can run rarely (fewer database wake-ups).
 * Nothing is sent if the transaction rolls back. Any failure is only logged: the event stays PENDING in the
 * outbox and the backup poll (AutomaticOutboxDispatcher) sends it. The outbox claim prevents double sends.
 */
public class ImmediateOutboxDispatcher implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(ImmediateOutboxDispatcher.class);

    private final OutboxDispatchService dispatcher;
    private final ExecutorService executor;

    public ImmediateOutboxDispatcher(OutboxDispatchService dispatcher, ExecutorService executor) {
        this.dispatcher = Objects.requireNonNull(dispatcher);
        this.executor = Objects.requireNonNull(executor);
    }

    /** Call inside the transaction that created the job. */
    public void dispatchAfterCommit(UUID jobId) {
        Objects.requireNonNull(jobId, "Job ID required");
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { submit(jobId); }
            });
        } else {
            submit(jobId);
        }
    }

    private void submit(UUID jobId) {
        try {
            executor.execute(() -> send(jobId));
        } catch (RejectedExecutionException shuttingDown) {
            log.info("Immediate dispatch skipped for job {}; the outbox poll will send it", jobId);
        }
    }

    void send(UUID jobId) {
        try {
            dispatcher.dispatchJob(jobId);
        } catch (RuntimeException error) {
            log.warn("Immediate dispatch failed for job {}; the outbox poll will retry (error_type={})",
                jobId, error.getClass().getSimpleName());
        }
    }

    @Override
    public void close() {
        executor.shutdown();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException interrupted) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}