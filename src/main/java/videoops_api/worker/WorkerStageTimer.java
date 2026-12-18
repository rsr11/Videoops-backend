package videoops_api.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Logs durations only; never includes URLs, keys, payloads or credentials. */
final class WorkerStageTimer implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(WorkerStageTimer.class);
    private final long start = System.nanoTime();
    private final UUID jobId;
    private final String stage;
    private boolean successful;

    WorkerStageTimer(UUID jobId, String stage) {
        this.jobId = jobId;
        this.stage = stage;
    }
    void success() { successful = true; }
    @Override public void close() {
        log.info("worker_stage job_id={} stage={} outcome={} duration_ms={}", jobId, stage,
            successful ? "success" : "not_completed", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
    }
}
