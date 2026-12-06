
package videoops_api.worker;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

@Service
@Profile("worker")
public class WorkerLeaseHeartbeat {

    private static final Logger log =
        LoggerFactory.getLogger(WorkerLeaseHeartbeat.class);

    private static final long INTERVAL_SECONDS = 30;

    private final WorkerJobLeaseService leaseService;
    private final ScheduledExecutorService scheduler;

    @Autowired
    public WorkerLeaseHeartbeat(
            WorkerJobLeaseService leaseService
    ) {
        this(
            leaseService,
            Executors.newScheduledThreadPool(2, task -> {
                Thread thread = new Thread(
                    task,
                    "videoops-worker-lease-heartbeat"
                );
                thread.setDaemon(true);
                return thread;
            })
        );
    }

    // Allows unit tests to inject a mock scheduler.
    WorkerLeaseHeartbeat(
            WorkerJobLeaseService leaseService,
            ScheduledExecutorService scheduler
    ) {
        this.leaseService = Objects.requireNonNull(leaseService);
        this.scheduler = Objects.requireNonNull(scheduler);
    }

    public LeaseHandle start(
            UUID jobId,
            UUID claimToken
    ) {
        Objects.requireNonNull(jobId);
        Objects.requireNonNull(claimToken);

        ActiveLease lease =
            new ActiveLease(jobId, claimToken);

        // Verify ownership before processing begins.
        lease.assertOwned();

        ScheduledFuture<?> future =
            scheduler.scheduleAtFixedRate(
                lease::renewIfActive,
                INTERVAL_SECONDS,
                INTERVAL_SECONDS,
                TimeUnit.SECONDS
            );

        lease.attach(future);

        return lease;
    }

    public interface LeaseHandle extends AutoCloseable {

        void assertOwned();

        @Override
        void close();
    }

    private final class ActiveLease
            implements LeaseHandle {

        private final UUID jobId;
        private final UUID claimToken;

        private final AtomicBoolean closed =
            new AtomicBoolean(false);

        private final AtomicReference<RuntimeException> failure =
            new AtomicReference<>();

        private ScheduledFuture<?> future;

        private ActiveLease(
                UUID jobId,
                UUID claimToken
        ) {
            this.jobId = jobId;
            this.claimToken = claimToken;
        }

        private void attach(ScheduledFuture<?> future) {
            this.future = future;
        }

        private void recordFailure(
                RuntimeException exception
        ) {
            if (failure.compareAndSet(null, exception)) {
                log.error(
                    "Processing lease renewal failed for job {}",
                    jobId,
                    exception
                );
            }
        }

        private void renewIfActive() {

            if (closed.get() || failure.get() != null) {
                return;
            }

            try {
                boolean renewed = leaseService.renew(
                    jobId,
                    claimToken
                );

                if (!renewed) {
                    recordFailure(
                        new IllegalStateException(
                            "Worker no longer owns job: " + jobId
                        )
                    );
                }

            } catch (RuntimeException error) {
                recordFailure(
                    new IllegalStateException(
                        "Could not renew lease for job: " + jobId,
                        error
                    )
                );
            }
        }

        @Override
        public void assertOwned() {

            if (closed.get()) {
                throw new IllegalStateException(
                    "Processing lease is closed"
                );
            }

            RuntimeException previousFailure =
                failure.get();

            if (previousFailure != null) {
                throw previousFailure;
            }

            // Synchronous database verification at a
            // critical processing boundary.
            renewIfActive();

            RuntimeException currentFailure =
                failure.get();

            if (currentFailure != null) {
                throw currentFailure;
            }
        }

        @Override
        public void close() {

            if (closed.compareAndSet(false, true)) {
                if (future != null) {
                    future.cancel(false);
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }
}
