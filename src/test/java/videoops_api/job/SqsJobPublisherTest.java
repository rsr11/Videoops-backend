
package videoops_api.job;

import org.junit.jupiter.api.Test;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

import java.util.UUID;

import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SqsJobPublisherTest {

    @Test
    void shouldPublishJobEventToSqs() {

        SqsClient sqsClient = mock(SqsClient.class);

        String queueUrl =
            "https://sqs.ap-south-1.amazonaws.com/123456789012/videoops-render-dev";

        UUID eventId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();

        when(sqsClient.sendMessage(
            any(SendMessageRequest.class)
        )).thenReturn(
            SendMessageResponse.builder()
                .messageId("test-message-123")
                .build()
        );

        SqsJobPublisher publisher =
            new SqsJobPublisher(sqsClient, queueUrl);

        String messageId =
            publisher.publish(eventId, jobId);

        assertEquals("test-message-123", messageId);

        ArgumentCaptor<SendMessageRequest> captor =
            ArgumentCaptor.forClass(SendMessageRequest.class);

        verify(sqsClient).sendMessage(
            captor.capture()
        );

        SendMessageRequest request =
            captor.getValue();

        assertEquals(queueUrl, request.queueUrl());

        assertTrue(
            request.messageBody().contains(
                jobId.toString()
            )
        );

        assertTrue(
            request.messageBody().contains(
                eventId.toString()
            )
        );

        assertTrue(
            request.messageBody().contains(
                "RENDER_REQUESTED"
            )
        );
    }
}
