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
