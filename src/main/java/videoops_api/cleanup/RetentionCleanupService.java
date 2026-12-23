package videoops_api.cleanup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import videoops_api.plan.Plan;
import videoops_api.plan.PlanCatalog;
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
 * apart from deleted_at) and compared with the owner's plan retention (videoops.plans.<plan>.retention-days).
 * OwnedJobQueryService reports the same moment as expiresAt. Dry-run mode only counts and logs.
 */
public class RetentionCleanupService {
    private static final Logger log = LoggerFactory.getLogger(RetentionCleanupService.class);
    private static final String EXPIRED = """
        FROM render_jobs j JOIN videoops_users u ON u.id = j.owner_id
        WHERE j.deleted_at IS NULL AND j.status IN ('COMPLETED','FAILED')
          AND j.source_bucket=? AND j.source_s3_key IS NOT NULL
          AND j.updated_at < clock_timestamp() - (CASE u.plan WHEN 'PRO' THEN ? WHEN 'AGENCY' THEN ? ELSE ? END
                                                  * interval '1 day')
        """;

    private final JdbcTemplate jdbc;
    private final OwnedJobDeletionService deletion;
    private final String bucket;
    private final int freeDays, proDays, agencyDays, batch;
    private final boolean dryRun;

    public RetentionCleanupService(JdbcTemplate jdbc, OwnedJobDeletionService deletion, String bucket,
                                   PlanCatalog plans, int batch, boolean dryRun) {
        this.jdbc = Objects.requireNonNull(jdbc);
        this.deletion = Objects.requireNonNull(deletion);
        this.bucket = Objects.requireNonNull(bucket);
        if (bucket.isBlank() || batch < 1 || batch > 100)
            throw new IllegalArgumentException("Invalid retention configuration");
        // PlanCatalog has already checked 1-3650 days for every plan.
        this.freeDays = plans.limits(Plan.FREE).retentionDays();
        this.proDays = plans.limits(Plan.PRO).retentionDays();
        this.agencyDays = plans.limits(Plan.AGENCY).retentionDays();
        this.batch = batch; this.dryRun = dryRun;
    }

    public Result runOnce() {
        if (dryRun) {
            long eligible = Objects.requireNonNull(
                jdbc.queryForObject("SELECT count(*) " + EXPIRED, Long.class, bucket, proDays, agencyDays, freeDays));
            log.info("Retention dry run: {} finished job(s) past their plan's retention would be deleted (FREE {} day(s))",
                eligible, freeDays);
            return new Result(eligible, 0, 0, 0, true);
        }
        var jobs = jdbc.query("SELECT j.id, j.owner_id " + EXPIRED + " ORDER BY j.updated_at, j.id LIMIT ?",
            (rs, n) -> new Candidate(rs.getObject("id", UUID.class), rs.getObject("owner_id", UUID.class)),
            bucket, proDays, agencyDays, freeDays, batch);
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
        log.info("Retention completed: deleted={}, skipped={}, failed={} (FREE retention {} day(s))", deleted, skipped, failed, freeDays);
        return new Result(jobs.size(), deleted, skipped, failed, false);
    }

    private record Candidate(UUID id, UUID owner) {}
    public record Result(long eligible, int deleted, int skipped, int failed, boolean dryRun) {}
}