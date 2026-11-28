
package videoops_api.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class OutboxDispatchServiceTest {

    private OutboxClaimService claimService;
    private SqsJobPublisher publisher;
    private OutboxCompletionService completionService;
    private OutboxDispatchService dispatcher;
    private OutboxRetryService retryService;

    private ClaimedOutboxEvent event;

    
@BeforeEach
void setUp() {

    claimService = mock(OutboxClaimService.class);
    publisher = mock(SqsJobPublisher.class);

    completionService =
            mock(OutboxCompletionService.class);

    retryService = mock(OutboxRetryService.class);

    dispatcher = new OutboxDispatchService(
        claimService,
        publisher,
        completionService,
        retryService
    );

    event = new ClaimedOutboxEvent(
        UUID.randomUUID(),
        UUID.randomUUID(),
        "RENDER_REQUESTED",
        1,
        OffsetDateTime.now(ZoneOffset.UTC)
            .plusMinutes(2)
    );
}


    @Test
    void shouldPublishAndMarkEventSent() {

        when(claimService.claimNext(
            Duration.ofMinutes(2)
        )).thenReturn(Optional.of(event));

        when(publisher.publish(
            event.eventId(),
            event.jobId()
        )).thenReturn("sqs-message-123");

        when(completionService.markSent(event))
            .thenReturn(true);

        boolean result = dispatcher.dispatchOnce();

        assertTrue(result);

        verify(publisher).publish(
            event.eventId(),
            event.jobId()
        );

        verify(completionService).markSent(event);
    }

    @Test
    void shouldReturnFalseWhenOutboxIsEmpty() {

        when(claimService.claimNext(
            Duration.ofMinutes(2)
        )).thenReturn(Optional.empty());

        boolean result = dispatcher.dispatchOnce();

        assertFalse(result);

        verifyNoInteractions(
            publisher,
            completionService
        );
    }

    @Test
    void shouldNotMarkSentWhenSqsFails() {

        when(claimService.claimNext(
            Duration.ofMinutes(2)
        )).thenReturn(Optional.of(event));

        when(publisher.publish(
            event.eventId(),
            event.jobId()
        )).thenThrow(
            new RuntimeException("SQS unavailable")
        );

        assertThrows(
            RuntimeException.class,
            () -> dispatcher.dispatchOnce()
        );

        verifyNoInteractions(completionService);
        verify(retryService).recordFailure(
    eq(event),
    anyString()
);
    }

    
@Test
void shouldScheduleRetryWhenSqsReturnsEmptyMessageId() {

    when(claimService.claimNext(
        Duration.ofMinutes(2)
    )).thenReturn(Optional.of(event));

    when(publisher.publish(
        event.eventId(),
        event.jobId()
    )).thenReturn("");

    when(retryService.recordFailure(
        eq(event),
        anyString()
    )).thenReturn(true);

    assertThrows(
        IllegalStateException.class,
        () -> dispatcher.dispatchOnce()
    );

    verify(retryService).recordFailure(
        eq(event),
        anyString()
    );

    verifyNoInteractions(completionService);
}



@Test
void shouldPreserveOriginalErrorWhenRetryUpdateFails() {

    when(claimService.claimNext(
        Duration.ofMinutes(2)
    )).thenReturn(Optional.of(event));

    RuntimeException sqsError =
        new RuntimeException("SQS unavailable");

    when(publisher.publish(
        event.eventId(),
        event.jobId()
    )).thenThrow(sqsError);

    when(retryService.recordFailure(
        eq(event),
        anyString()
    )).thenThrow(
        new RuntimeException("Database unavailable")
    );

    RuntimeException thrown = assertThrows(
        RuntimeException.class,
        () -> dispatcher.dispatchOnce()
    );

    // Preserve original SQS exception
    assertSame(sqsError, thrown);

    // Database error is attached for diagnosis
    assertEquals(
        1,
        thrown.getSuppressed().length
    );

    verifyNoInteractions(completionService);
}



@Test
void shouldDispatchOnlySelectedJob() {

    UUID selectedJobId = event.jobId();

    when(claimService.claimForJob(
        eq(selectedJobId),
        eq(Duration.ofMinutes(2))
    )).thenReturn(Optional.of(event));

    when(publisher.publish(
        event.eventId(),
        selectedJobId
    )).thenReturn("sqs-message-456");

    when(completionService.markSent(event))
        .thenReturn(true);

    boolean result =
        dispatcher.dispatchJob(selectedJobId);

    assertTrue(result);

    verify(claimService).claimForJob(
        selectedJobId,
        Duration.ofMinutes(2)
    );

    // Must not claim arbitrary pending events
    verify(claimService, never())
        .claimNext(any());

    verify(publisher).publish(
        event.eventId(),
        selectedJobId
    );

    verify(completionService).markSent(event);

    verifyNoInteractions(retryService);
}



}
