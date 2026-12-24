package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkerPollingLoopTest {

    private SqsWorkerReceiver receiver;
    private WorkerJobProcessor processor;
    private SqsWorkerVisibilityHeartbeat visibility;
    private SqsWorkerVisibilityHeartbeat.VisibilityHandle handle;
    private WorkerJobClaimService claims;
    private WorkerPollingLoop loop;
    private ReceivedRenderJob received;

    @BeforeEach
    void setup() {
        receiver = mock(SqsWorkerReceiver.class);
        processor = mock(WorkerJobProcessor.class);
        visibility = mock(SqsWorkerVisibilityHeartbeat.class);
        handle = mock(SqsWorkerVisibilityHeartbeat.VisibilityHandle.class);
        claims = mock(WorkerJobClaimService.class);

        loop = new WorkerPollingLoop(receiver, processor, visibility, claims);

        received = new ReceivedRenderJob(
            "message-id",
            "receipt-handle",
            new RenderJobMessage(
                1,
                "RENDER_REQUESTED",
                UUID.randomUUID(),
                UUID.randomUUID()
            )
        );

        when(visibility.start(received)).thenReturn(handle);
    }

    @Test
    void emptyQueueDoesNotStartProcessing() throws Exception {
        when(receiver.receiveOne()).thenReturn(Optional.empty());

        loop.pollOnce();

        verify(claims).failExpiredExhausted();
        verifyNoInteractions(processor, visibility);
    }

    @Test
    void emptyPollsTouchTheDatabaseOnlyOncePerSweepInterval() throws Exception {
        long[] now = {0L};
        loop.nanoClock = () -> now[0];
        when(receiver.receiveOne()).thenReturn(Optional.empty());

        loop.pollOnce();   // first poll after start-up sweeps
        now[0] += java.util.concurrent.TimeUnit.MINUTES.toNanos(59);
        loop.pollOnce();
        loop.pollOnce();
        verify(claims, times(1)).failExpiredExhausted();

        now[0] += java.util.concurrent.TimeUnit.MINUTES.toNanos(1);   // an hour after the first sweep
        loop.pollOnce();
        verify(claims, times(2)).failExpiredExhausted();
        verify(claims, never()).recommendedVisibilityDelay(any());
    }

    @Test
    void everyMessageSweepsBeforeItIsProcessed() throws Exception {
        long[] now = {0L};
        loop.nanoClock = () -> now[0];
        when(receiver.receiveOne()).thenReturn(Optional.empty(), Optional.of(received));
        when(processor.process(received)).thenReturn(true);

        loop.pollOnce();   // start-up sweep
        loop.pollOnce();   // a minute later a message arrives: sweep again, then process

        var order = inOrder(claims, processor);
        order.verify(claims, times(2)).failExpiredExhausted();
        order.verify(processor).process(received);
    }

    @Test
    void sweepIntervalMustBeSensible() {
        assertThrows(IllegalStateException.class, () -> loop.configureExpirySweep(59_000L));
        assertThrows(IllegalStateException.class, () -> loop.configureExpirySweep(86_400_001L));
        assertDoesNotThrow(() -> loop.configureExpirySweep(600_000L));
    }

    @Test
    void successfulJobIsNotDeferred() throws Exception {
        when(receiver.receiveOne()).thenReturn(Optional.of(received));
        when(processor.process(received)).thenReturn(true);

        loop.pollOnce();

        verify(processor).process(received);
        verify(handle).assertHealthy();
        verify(handle).close();
        verify(visibility, never()).defer(any(), anyInt());
    }

    @Test
    void busyJobIsDeferredUntilItsDatabaseLease() throws Exception {
        when(receiver.receiveOne()).thenReturn(Optional.of(received));
        when(processor.process(received)).thenReturn(false);
        when(claims.recommendedVisibilityDelay(received.payload().jobId()))
            .thenReturn(600);

        loop.pollOnce();

        verify(processor).process(received);
        verify(visibility).defer(received, 600);
        verify(handle).close();
    }

    @Test
    void processingErrorDoesNotDeleteSqsMessage() throws Exception {
        when(receiver.receiveOne()).thenReturn(Optional.of(received));
        when(processor.process(received))
            .thenThrow(new IOException("FFmpeg failed"));
        when(claims.recommendedVisibilityDelay(received.payload().jobId()))
            .thenReturn(30);

        loop.pollOnce();

        verify(processor, times(1)).process(received);
        verify(visibility).defer(received, 30);
        verify(handle).close();
        verifyNoMoreInteractions(processor);
    }
}