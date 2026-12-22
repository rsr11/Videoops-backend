package videoops_api.cleanup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import videoops_api.workspace.OwnedJobDeletionService;

import java.util.Objects;
import java.util.UUID;

/**
 * Automatic deletion: finished workspace jobs (COMPLETED or FAILED) whose files are older than the
 * retention period are deleted through OwnedJobDeletionService, exactly like a user's own delete:
 * same locks, shared uploads kept until their last job goes, S3 failures retried on the next run,
 * soft delete, and no quota is ever given back.
 *
 * The age is measured from when the job finished (updated_at; a finished job is not updated again
 * apart from deleted_at). Dry-run mode only counts and logs; nothing is deleted.
 */
public class RetentionCleanupService {
    private static final Logger log = LoggerFactory.getLogger(RetentionCleanupService.class);
    private static final String EXPIRED = """
        FROM render_jobs
        WHERE deleted_at IS NULL AND status IN ('COMPLETED','FAILED')
          AND owner_id IS NOT NULL AND source_bucket=? AND source_s3_key IS NOT NULL
          AND updated_at < clock_timestamp() - (? * interval '1 day')
        """;

    private final JdbcTemplate jdbc;
    private final OwnedJobDeletionService deletion;
    private final String bucket;
    private final int days, batch;
    private final boolean dryRun;

    public RetentionCleanupService(JdbcTemplate jdbc, OwnedJobDeletionService deletion, String bucket,
                                   int days, int batch, boolean dryRun) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.deletion = Objects.requireNonNull(deletion);
        this.bucket = Objects.requireNonNull(bucket);
        if (bucket.isBlank() || days < 1 || days > 3650 || batch < 1 || batch > 100)
            throw new IllegalArgumentException("Invalid retention configuration");
        this.days = days; this.batch = batch; this.dryRun = dryRun;
    }

    public Result runOnce() {
        if (dryRun) {
            long eligible = Objects.requireNonNull(
                jdbc.queryForObject("SELECT count(*) " + EXPIRED, Long.class, bucket, days));
            log.info("Retention dry run: {} finished job(s) older than {} day(s) would be deleted", eligible, days);
            return new Result(eligible, 0, 0, 0, true);
        }
        var jobs = jdbc.query("SELECT id, owner_id " + EXPIRED + " ORDER BY updated_at, id LIMIT ?",
            (rs, n) -> new Candidate(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class)),
            bucket, days, batch);
        int deleted = 0, skipped = 0, failed = 0;
        for (Candidate job : jobs) {
            try {
                deletion.delete(job.owner(), job.id());
                deleted++;
            } catch (ResponseStatusException error) {
                // 404/409: gone or changed since it was selected. 503: S3 failed; the job stays and is retried next run.
                if (error.getStatusCode().value() == 503) failed++; else skipped++;
            } catch (RuntimeException error) {
                failed++;
                log.warn("Retention delete failed for job {} (exception type={})", job.id(), error.getClass().getSimpleName());
            }
        }
        log.info("Retention completed: deleted={}, skipped={}, failed={} (older than {} day(s))", deleted, skipped, failed, days);
        return new Result(jobs.size(), deleted, skipped, failed, false);
    }

    private record Candidate(UUID id, UUID owner) {}
    public record Result(long eligible, int deleted, int skipped, int failed, boolean dryRun) {}
}