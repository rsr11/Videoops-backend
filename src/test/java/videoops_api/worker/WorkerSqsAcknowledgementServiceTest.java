package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerSqsAcknowledgementServiceTest {

    private static final String QUEUE_URL =
        "https://sqs.ap-south-1.amazonaws.com/" +
        "123456789012/videoops-render-dev";

    private SqsClient sqsClient;
    private JdbcTemplate jdbcTemplate;
    private WorkerSqsAcknowledgementService service;
    private UUID jobId;
    private UUID eventId;
    private ReceivedRenderJob received;

    @BeforeEach
    void setUp() {
        sqsClient = mock(SqsClient.class);
        jdbcTemplate = mock(JdbcTemplate.class);

        service = new WorkerSqsAcknowledgementService(
            sqsClient, jdbcTemplate, QUEUE_URL
        );

        jobId = UUID.randomUUID();
        eventId = UUID.randomUUID();
        received = new ReceivedRenderJob(
            "sqs-message-123",
            "receipt-handle-123",
            new RenderJobMessage(
                1, "RENDER_REQUESTED", eventId, jobId
            )
        );
    }

    @Test
    void shouldDeleteMessageWhenJobCompleted() {
        when(jdbcTemplate.queryForObject(
            anyString(), eq(Boolean.class), eq(jobId), eq(eventId)
        )).thenReturn(true);

        assertTrue(service.acknowledgeIfCompleted(received));

        ArgumentCaptor<DeleteMessageRequest> captor =
            ArgumentCaptor.forClass(DeleteMessageRequest.class);

        verify(sqsClient).deleteMessage(captor.capture());
        assertEquals(QUEUE_URL, captor.getValue().queueUrl());
        assertEquals("receipt-handle-123", captor.getValue().receiptHandle());
    }

    @Test
    void shouldNotDeleteMessageWhenJobIncomplete() {
        when(jdbcTemplate.queryForObject(
            anyString(), eq(Boolean.class), eq(jobId), eq(eventId)
        )).thenReturn(false);

        assertFalse(service.acknowledgeIfCompleted(received));
        verifyNoInteractions(sqsClient);
    }

    @Test
    void shouldRejectMissingReceiptHandle() {
        ReceivedRenderJob invalid = new ReceivedRenderJob(
            "sqs-message-123", "", received.payload()
        );

        assertThrows(IllegalArgumentException.class,
            () -> service.acknowledgeIfCompleted(invalid));

        verifyNoInteractions(sqsClient, jdbcTemplate);
    }

    @Test
    void shouldPropagateSqsDeletionFailure() {
        when(jdbcTemplate.queryForObject(
            anyString(), eq(Boolean.class), eq(jobId), eq(eventId)
        )).thenReturn(true);

        when(sqsClient.deleteMessage(any(DeleteMessageRequest.class)))
            .thenThrow(SqsException.builder()
                .statusCode(503)
                .message("SQS unavailable")
                .build());

        assertThrows(SqsException.class,
            () -> service.acknowledgeIfCompleted(received));

        verify(sqsClient).deleteMessage(any(DeleteMessageRequest.class));
    }
}
