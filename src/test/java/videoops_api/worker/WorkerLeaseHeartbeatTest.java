
package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerLeaseHeartbeatTest {

    private WorkerJobLeaseService leaseService;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> future;

    private WorkerLeaseHeartbeat heartbeat;

    private UUID jobId;
    private UUID claimToken;

    @BeforeEach
    void setUp() {

        leaseService = mock(WorkerJobLeaseService.class);

        scheduler = mock(ScheduledExecutorService.class);
        future = mock(ScheduledFuture.class);

        heartbeat = new WorkerLeaseHeartbeat(
            leaseService,
            scheduler
        );

        jobId = UUID.randomUUID();
        claimToken = UUID.randomUUID();

       
doReturn(future)
    .when(scheduler)
    .scheduleAtFixedRate(
        any(Runnable.class),
        eq(30L),
        eq(30L),
        eq(TimeUnit.SECONDS)
    );

    }

    private Runnable scheduledHeartbeat() {

        ArgumentCaptor<Runnable> captor =
            ArgumentCaptor.forClass(Runnable.class);

        verify(scheduler).scheduleAtFixedRate(
            captor.capture(),
            eq(30L),
            eq(30L),
            eq(TimeUnit.SECONDS)
        );

        return captor.getValue();
    }

    @Test
    void shouldRenewAndCancelHeartbeat() {

        when(leaseService.renew(jobId, claimToken))
            .thenReturn(true);

        var handle = heartbeat.start(
            jobId,
            claimToken
        );

        // Initial renewal plus explicit ownership check.
        handle.assertOwned();

        // Simulate one scheduled heartbeat tick.
        Runnable tick = scheduledHeartbeat();
        tick.run();

        verify(leaseService, times(3))
            .renew(jobId, claimToken);

        handle.close();

        verify(future).cancel(false);

        // A closed handle must not renew again.
        tick.run();

        verify(leaseService, times(3))
            .renew(jobId, claimToken);
    }

    @Test
    void shouldRejectInvalidLeaseAtStartup() {

        when(leaseService.renew(jobId, claimToken))
            .thenReturn(false);

        assertThrows(
            IllegalStateException.class,
            () -> heartbeat.start(jobId, claimToken)
        );

        verifyNoInteractions(scheduler);
    }

    @Test
    void shouldDetectOwnershipLossDuringHeartbeat() {

        when(leaseService.renew(jobId, claimToken))
            .thenReturn(true, false);

        var handle = heartbeat.start(
            jobId,
            claimToken
        );

        // First scheduled renewal fails.
        scheduledHeartbeat().run();

        assertThrows(
            IllegalStateException.class,
            handle::assertOwned
        );

        handle.close();
    }

    @Test
    void shouldDetectDatabaseRenewalFailure() {

        when(leaseService.renew(jobId, claimToken))
            .thenReturn(true)
            .thenThrow(
                new IllegalStateException("Database unavailable")
            );

        var handle = heartbeat.start(
            jobId,
            claimToken
        );

        assertThrows(
            IllegalStateException.class,
            handle::assertOwned
        );

        // No further processing with unhealthy ownership.
        handle.close();

        verify(future).cancel(false);
    }
}
