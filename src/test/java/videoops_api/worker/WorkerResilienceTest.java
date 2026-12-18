package videoops_api.worker;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SqsException;
import software.amazon.awssdk.services.sqs.model.GetQueueAttributesRequest;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class WorkerResilienceTest {
    final SqsWorkerReceiver receiver = mock(SqsWorkerReceiver.class);
    final WorkerJobProcessor processor = mock(WorkerJobProcessor.class);
    final SqsWorkerVisibilityHeartbeat visibility = mock(SqsWorkerVisibilityHeartbeat.class);
    final WorkerJobClaimService claims = mock(WorkerJobClaimService.class);
    final WorkerPollingLoop loop = new WorkerPollingLoop(receiver, processor, visibility, claims);

    @Test void receiveFailureEscapesToBackoffWithoutClaiming() {
        when(receiver.receiveOne()).thenThrow(new IllegalStateException("receive failed"));
        assertThrows(IllegalStateException.class, loop::pollOnce);
        verifyNoInteractions(processor, visibility);
    }

    @Test void readinessDisabledDoesNotCallAws() {
        SqsClient sqs = mock(SqsClient.class);
        loop.configureReadiness(sqs, "https://example.invalid/queue", false);
        loop.checkQueueReadiness();
        verifyNoInteractions(sqs);
    }

    @Test void readinessRequestsOnlyQueueArnWithoutReceivingMessages() {
        SqsClient sqs = mock(SqsClient.class);
        loop.configureReadiness(sqs, "https://example.invalid/queue", true);
        loop.checkQueueReadiness();
        verify(sqs).getQueueAttributes(org.mockito.ArgumentMatchers.<Consumer<GetQueueAttributesRequest.Builder>>argThat(fn -> {
            var builder = GetQueueAttributesRequest.builder();
            fn.accept(builder);
            var request = builder.build();
            return request.queueUrl().equals("https://example.invalid/queue") &&
                request.attributeNames().equals(java.util.List.of(QueueAttributeName.QUEUE_ARN));
        }));
        verifyNoMoreInteractions(sqs);
    }

    @Test void readinessRejectsAwsAuthorizationFailure() {
        SqsClient sqs = mock(SqsClient.class);
        when(sqs.getQueueAttributes(org.mockito.ArgumentMatchers.<Consumer<GetQueueAttributesRequest.Builder>>any()))
            .thenThrow(SqsException.builder().statusCode(403).message("denied").build());
        loop.configureReadiness(sqs, "https://example.invalid/queue", true);
        assertThrows(SqsException.class, loop::checkQueueReadiness);
        verifyNoInteractions(receiver, processor);
    }

    @Test void shutdownDrainsClaimedJobBeforeLifecycleCallback() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stopped = new CountDownLatch(1);
        var message = new ReceivedRenderJob("msg", "receipt",
            new RenderJobMessage(1, "RENDER_REQUESTED", UUID.randomUUID(), UUID.randomUUID()));
        var handle = mock(SqsWorkerVisibilityHeartbeat.VisibilityHandle.class);
        when(receiver.receiveOne()).thenReturn(Optional.of(message));
        when(visibility.start(message)).thenReturn(handle);
        when(processor.process(message)).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
            return true;
        });
        try {
            loop.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            loop.stop(stopped::countDown);
            assertFalse(stopped.await(100, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            loop.stop();
        }
        assertTrue(stopped.await(5, TimeUnit.SECONDS));
        verify(processor, times(1)).process(message);
        verify(handle).close();
    }
}
