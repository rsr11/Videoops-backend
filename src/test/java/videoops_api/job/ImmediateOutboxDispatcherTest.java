package videoops_api.job;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionSynchronizationUtils;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ImmediateOutboxDispatcherTest {
    /** Runs tasks on the calling thread, so the tests need no waiting. */
    static class DirectExecutor extends AbstractExecutorService {
        boolean shutdown;
        @Override public void execute(Runnable task) {
            if (shutdown) throw new java.util.concurrent.RejectedExecutionException("shut down");
            task.run();
        }
        @Override public void shutdown() { shutdown = true; }
        @Override public List<Runnable> shutdownNow() { shutdown = true; return List.of(); }
        @Override public boolean isShutdown() { return shutdown; }
        @Override public boolean isTerminated() { return shutdown; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }

    OutboxDispatchService outbox;
    DirectExecutor executor;
    ImmediateOutboxDispatcher immediate;
    final UUID job = UUID.randomUUID();

    @BeforeEach void setup() {
        outbox = mock(OutboxDispatchService.class);
        executor = new DirectExecutor();
        immediate = new ImmediateOutboxDispatcher(outbox, executor);
    }

    @AfterEach void clearTransaction() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) TransactionSynchronizationManager.clearSynchronization();
    }

    @Test void sendsOnlyAfterTheTransactionCommits() {
        TransactionSynchronizationManager.initSynchronization();
        immediate.dispatchAfterCommit(job);
        verifyNoInteractions(outbox);   // the job is not visible to other connections yet

        TransactionSynchronizationUtils.invokeAfterCommit(TransactionSynchronizationManager.getSynchronizations());
        verify(outbox).dispatchJob(job);
    }

    @Test void nothingIsSentWhenTheTransactionRollsBack() {
        TransactionSynchronizationManager.initSynchronization();
        immediate.dispatchAfterCommit(job);
        TransactionSynchronizationUtils.invokeAfterCompletion(TransactionSynchronizationManager.getSynchronizations(),
            TransactionSynchronization.STATUS_ROLLED_BACK);
        verifyNoInteractions(outbox);
    }

    @Test void outsideATransactionItSendsRightAway() {
        immediate.dispatchAfterCommit(job);
        verify(outbox).dispatchJob(job);
    }

    @Test void aFailedSendIsLeftToTheBackupPoll() {
        when(outbox.dispatchJob(job)).thenThrow(new IllegalStateException("SQS unavailable"));
        assertDoesNotThrow(() -> immediate.dispatchAfterCommit(job));
        verify(outbox).dispatchJob(job);
    }

    @Test void afterShutdownNothingIsSentAndNothingFails() {
        immediate.close();
        assertDoesNotThrow(() -> immediate.dispatchAfterCommit(job));
        verifyNoInteractions(outbox);
    }
}