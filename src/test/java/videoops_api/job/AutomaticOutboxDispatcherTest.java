
package videoops_api.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AutomaticOutboxDispatcherTest {

    private OutboxDispatchService dispatcher;
    private AutomaticOutboxDispatcher automatic;

    @BeforeEach
    void setUp() {

        dispatcher = mock(
            OutboxDispatchService.class
        );

        automatic = new AutomaticOutboxDispatcher(
            dispatcher,
            10,
            false
        );
    }

    @Test
    void shouldStopWhenNoPendingEventsExist() {

        when(dispatcher.dispatchOnce())
            .thenReturn(false);

        automatic.dispatchBatch();

        verify(dispatcher, times(1))
            .dispatchOnce();
    }

    @Test
    void shouldDispatchMultiplePendingEvents() {

        when(dispatcher.dispatchOnce())
            .thenReturn(true, true, true, false);

        automatic.dispatchBatch();

        // Three successful events and one empty claim.
        verify(dispatcher, times(4))
            .dispatchOnce();
    }

    @Test
    void shouldRespectMaximumBatchSize() {

        when(dispatcher.dispatchOnce())
            .thenReturn(true);

        automatic.dispatchBatch();

        verify(dispatcher, times(10))
            .dispatchOnce();

        verifyNoMoreInteractions(dispatcher);
    }

    @Test
    void shouldContinueWithNextCycleAfterFailure() {

        when(dispatcher.dispatchOnce())
            .thenThrow(
                new IllegalStateException(
                    "SQS temporarily unavailable"
                )
            )
            .thenReturn(true, false);

        // First scheduled cycle fails.
        assertDoesNotThrow(
            automatic::dispatchBatch
        );

        verify(dispatcher, times(1))
            .dispatchOnce();

        // Next scheduled cycle resumes processing.
        assertDoesNotThrow(
            automatic::dispatchBatch
        );

        verify(dispatcher, times(3))
            .dispatchOnce();
    }

    @Test
    void shouldRejectSimultaneousManualAndAutomaticDispatch() {

        assertThrows(
            IllegalStateException.class,
            () -> new AutomaticOutboxDispatcher(
                dispatcher,
                10,
                true
            )
        );

        verifyNoInteractions(dispatcher);
    }
}

// $env:AWS_PROFILE = "videoops-iam"
// $env:AWS_REGION = "ap-south-1"
// $env:AWS_SQS_QUEUE_URL = "https://sqs.ap-south-1.amazonaws.com/432642185621/videoops-render-smoke-20261206092949"

// $env:SPRING_PROFILES_ACTIVE = "local"

// $env:VIDEOOPS_DISPATCH_MANUAL_ENABLED = "false"
// $env:VIDEOOPS_WORKER_POLLING_ENABLED = "false"

// $env:VIDEOOPS_OUTBOX_DISPATCHER_ENABLED = "true"

// $env:SERVER_ADDRESS = "127.0.0.1"

// .\mvnw.cmd spring-boot:run
