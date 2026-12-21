package videoops_api.workspace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;

import java.time.Duration;
import java.util.UUID;

/**
 * Deletes a finished workspace job: its output and (when no other live job uses it) its source
 * video are removed from S3, then the job is soft-deleted (render_jobs.deleted_at).
 *
 * Order matters for partial failures:
 *  1. Lock and check the job; retire the source upload if it is not shared, so no new job can use it.
 *  2. Delete the S3 objects. On failure the job stays visible and the client can simply retry;
 *     S3 deletes are idempotent.
 *  3. Mark the upload as deleted and hide the job.
 * Quota counters are never touched, so deleting does not give quota back.
 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.ownership.enabled"}, havingValue = "true")
public class OwnedJobDeletionService {
    private static final Logger log = LoggerFactory.getLogger(OwnedJobDeletionService.class);
    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final String SOURCE_PATTERN = "uploads/" + UUID_PATTERN + "\\.mp4";

    private final JdbcTemplate jdbc;
    private final S3Client s3;
    private final TransactionTemplate tx;
    private final String bucket;

    public OwnedJobDeletionService(JdbcTemplate jdbc, S3Client s3, PlatformTransactionManager transactions,
                                   @Value("${AWS_S3_BUCKET}") String bucket) {
        this.jdbc = jdbc; this.s3 = s3; this.bucket = bucket;
        this.tx = new TransactionTemplate(transactions);
    }

    public void delete(UUID owner, UUID jobId) {
        Plan plan = tx.execute(status -> prepare(owner, jobId));
        if (plan == null || plan.alreadyDeleted()) return;
        try {
            if (plan.outputKey() != null) deleteObject(plan.outputKey());
            if (plan.sourceKey() != null) deleteObject(plan.sourceKey());
        } catch (SdkException error) {
            log.warn("Deleting files for job {} failed; job kept visible for retry (exception type={})",
                jobId, error.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "Could not delete the video files. Please try again.");
        }
        tx.executeWithoutResult(status -> {
            if (plan.sourceKey() != null) {
                jdbc.update("""
                    UPDATE videoops_uploads SET cleanup_deleted_at=clock_timestamp(), cleanup_next_attempt_at=NULL
                    WHERE bucket=? AND object_key=? AND retired_at IS NOT NULL AND cleanup_deleted_at IS NULL
                    """, bucket, plan.sourceKey());
            }
            jdbc.update("UPDATE render_jobs SET deleted_at=clock_timestamp() WHERE id=? AND deleted_at IS NULL", jobId);
        });
    }

    private Plan prepare(UUID owner, UUID jobId) {
        var jobs = jdbc.query("""
            SELECT status, source_s3_key, output_bucket, output_s3_key, deleted_at IS NOT NULL AS deleted
            FROM render_jobs
            WHERE id=? AND owner_id=? AND source_bucket=? AND source_s3_key IS NOT NULL
            FOR UPDATE
            """, (rs, n) -> new Job(rs.getString("status"), rs.getString("source_s3_key"),
                rs.getString("output_bucket"), rs.getString("output_s3_key"), rs.getBoolean("deleted")),
            jobId, owner, bucket);
        if (jobs.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Cloud job not found");
        Job job = jobs.getFirst();
        if (job.deleted()) return new Plan(true, null, null);
        if (!"COMPLETED".equals(job.status()) && !"FAILED".equals(job.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Job is still processing and cannot be deleted yet");
        }

        String outputKey = bucket.equals(job.outputBucket()) && job.outputKey() != null
            && job.outputKey().matches("outputs/" + jobId + "/" + UUID_PATTERN + "/(vertical|square|landscape)\\.mp4")
            ? job.outputKey() : null;

        // Lock the upload row (job creation locks it too), then check for other live jobs in a new statement.
        var uploads = jdbc.query("""
            SELECT retired_at IS NOT NULL AS retired, cleanup_deleted_at IS NOT NULL AS gone
            FROM videoops_uploads WHERE bucket=? AND object_key=? AND owner_id=? FOR UPDATE
            """, (rs, n) -> new boolean[]{rs.getBoolean("retired"), rs.getBoolean("gone")},
            bucket, job.sourceKey(), owner);
        String sourceKey = null;
        if (!uploads.isEmpty() && job.sourceKey().matches(SOURCE_PATTERN)) {
            boolean shared = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM render_jobs
                    WHERE source_bucket=? AND source_s3_key=? AND id<>? AND deleted_at IS NULL)
                """, Boolean.class, bucket, job.sourceKey(), jobId));
            boolean retired = uploads.getFirst()[0], gone = uploads.getFirst()[1];
            if (!shared && !gone) {
                if (!retired) {
                    // Retiring blocks new jobs from this upload (V12 trigger + verifiedSource check).
                    jdbc.update("""
                        UPDATE videoops_uploads SET retired_at=clock_timestamp(), cleanup_next_attempt_at=clock_timestamp()
                        WHERE bucket=? AND object_key=? AND retired_at IS NULL
                        """, bucket, job.sourceKey());
                }
                sourceKey = job.sourceKey();
            }
        }
        return new Plan(false, outputKey, sourceKey);
    }

    private void deleteObject(String key) {
        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key)
            .overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(20))
                .apiCallAttemptTimeout(Duration.ofSeconds(8))).build());
    }

    private record Job(String status, String sourceKey, String outputBucket, String outputKey, boolean deleted) {}
    private record Plan(boolean alreadyDeleted, String outputKey, String sourceKey) {}
}