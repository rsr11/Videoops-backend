package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityRequest;
import software.amazon.awssdk.services.sqs.model.ChangeMessageVisibilityResponse;

import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SqsWorkerVisibilityHeartbeatTest {
    private SqsClient sqs;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> future;
    private SqsWorkerVisibilityHeartbeat heartbeat;
    private ReceivedRenderJob received;

    @BeforeEach
    void setup() {
        sqs = mock(SqsClient.class);
        scheduler = mock(ScheduledExecutorService.class);
        future = mock(ScheduledFuture.class);
        heartbeat = new SqsWorkerVisibilityHeartbeat(sqs, "https://sqs.test/queue", scheduler);
        received = new ReceivedRenderJob("message-id", "receipt-handle",
            new RenderJobMessage(1, "RENDER_REQUESTED", UUID.randomUUID(), UUID.randomUUID()));
        // doReturn avoids wildcard-capture problems with ScheduledFuture<?>.
        doReturn(future).when(scheduler).scheduleAtFixedRate(
            any(Runnable.class), eq(30L), eq(30L), eq(TimeUnit.SECONDS));
    }

    private Runnable scheduledTask() {
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleAtFixedRate(task.capture(), eq(30L), eq(30L), eq(TimeUnit.SECONDS));
        return task.getValue();
    }

    @Test
    void immediatelyExtendsVisibilityAndKeepsRenewing() {
        var handle = heartbeat.start(received);
        verify(sqs).changeMessageVisibility(argThat((ChangeMessageVisibilityRequest request) ->
            request.receiptHandle().equals("receipt-handle") && request.visibilityTimeout() == 120));
        scheduledTask().run();
        verify(sqs, times(2)).changeMessageVisibility(any(ChangeMessageVisibilityRequest.class));
        handle.assertHealthy();
        handle.close();
        verify(future).cancel(false);
        scheduledTask().run();
        verifyNoMoreInteractions(sqs);
    }

    @Test
    void renewalFailureMakesHandleUnhealthy() {
        when(sqs.changeMessageVisibility(any(ChangeMessageVisibilityRequest.class)))
            .thenReturn(ChangeMessageVisibilityResponse.builder().build())
            .thenThrow(new IllegalStateException("SQS temporarily unavailable"));
        var handle = heartbeat.start(received);
        scheduledTask().run();
        assertThrows(IllegalStateException.class, handle::assertHealthy);
        handle.close();
    }

    @Test
    void deferUpdatesOnlySpecifiedReceipt() {
        heartbeat.defer(received, 75);
        verify(sqs).changeMessageVisibility(argThat((ChangeMessageVisibilityRequest request) ->
            request.receiptHandle().equals("receipt-handle") && request.visibilityTimeout() == 75));
        verifyNoInteractions(scheduler);
    }
}
