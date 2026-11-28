
package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.*;

import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class SqsWorkerReceiverTest {

    private static final String QUEUE_URL =
        "https://sqs.ap-south-1.amazonaws.com/" +
        "123456789012/videoops-render-dev";

    private SqsClient sqsClient;
    private SqsWorkerReceiver receiver;

    @BeforeEach
    void setUp() {

        sqsClient = mock(SqsClient.class);

        WorkerMessageParser parser =
            new WorkerMessageParser(
                JsonMapper.builder().build()
            );

        receiver = new SqsWorkerReceiver(
            sqsClient,
            parser,
            QUEUE_URL
        );
    }

    @Test
    void shouldReceiveAndParseValidMessage() {

        UUID jobId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        String body = """
            {
              "schemaVersion": 1,
              "eventType": "RENDER_REQUESTED",
              "eventId": "%s",
              "jobId": "%s"
            }
            """.formatted(eventId, jobId);

        Message message = Message.builder()
            .messageId("sqs-msg-123")
            .receiptHandle("receipt-123")
            .body(body)
            .build();

        when(sqsClient.receiveMessage(
            any(ReceiveMessageRequest.class)
        )).thenReturn(
            ReceiveMessageResponse.builder()
                .messages(message)
                .build()
        );

        ReceivedRenderJob received =
            receiver.receiveOne().orElseThrow();

        assertEquals(
            jobId,
            received.payload().jobId()
        );

        assertEquals(
            eventId,
            received.payload().eventId()
        );

        assertEquals(
            "receipt-123",
            received.receiptHandle()
        );

        ArgumentCaptor<ReceiveMessageRequest> captor =
            ArgumentCaptor.forClass(
                ReceiveMessageRequest.class
            );

        verify(sqsClient).receiveMessage(
            captor.capture()
        );

        ReceiveMessageRequest request =
            captor.getValue();

        assertEquals(QUEUE_URL, request.queueUrl());
        assertEquals(1, request.maxNumberOfMessages());
        assertEquals(20, request.waitTimeSeconds());
        assertEquals(30, request.visibilityTimeout());
    }

    @Test
    void shouldReturnEmptyWhenQueueHasNoMessages() {

        when(sqsClient.receiveMessage(
            any(ReceiveMessageRequest.class)
        )).thenReturn(
            ReceiveMessageResponse.builder()
                .messages(java.util.List.of())
                .build()
        );

        assertTrue(receiver.receiveOne().isEmpty());
    }

    @Test
    void shouldRejectInvalidMessageWithoutDeletingIt() {

        Message message = Message.builder()
            .messageId("invalid-msg")
            .receiptHandle("receipt-invalid")
            .body("{ invalid json }")
            .build();

        when(sqsClient.receiveMessage(
            any(ReceiveMessageRequest.class)
        )).thenReturn(
            ReceiveMessageResponse.builder()
                .messages(message)
                .build()
        );

        assertThrows(
            IllegalArgumentException.class,
            () -> receiver.receiveOne()
        );

        verify(sqsClient, never()).deleteMessage(
            any(DeleteMessageRequest.class)
        );
    }
}
