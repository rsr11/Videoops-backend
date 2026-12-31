package videoops_api.worker;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import videoops_api.video.VideoPreset;

import videoops_api.job.FailureCode;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerJobClaimService {
    private final JdbcTemplate jdbcTemplate;

    public WorkerJobClaimService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
    }

    public Optional<WorkerJobInput> claim(UUID jobId, UUID eventId) {
        Objects.requireNonNull(jobId, "Job ID required");
        Objects.requireNonNull(eventId, "Event ID required");

        // One atomic UPDATE; PG row-level locking fences concurrent claims.
        UUID claimToken = UUID.randomUUID();
        String sql = """
            UPDATE render_jobs AS j SET
                status = 'PROCESSING',
                updated_at = NOW(),
                error = NULL,
                failure_code = NULL,
                worker_claim_token = ?,
                worker_lease_until = NOW() + (? * INTERVAL '1 second'),
                worker_attempt_count = j.worker_attempt_count + 1
            WHERE j.id = ?
              AND j.worker_attempt_count < ?
              AND (
                  (j.status = 'PENDING' AND j.worker_next_attempt_at <= NOW())
                  OR (
                      j.status = 'PROCESSING'
                      AND j.worker_claim_token IS NOT NULL
                      AND j.worker_lease_until <= NOW()
                  )
              )
              AND j.source_bucket IS NOT NULL
              AND j.source_s3_key IS NOT NULL
              AND EXISTS (
                  SELECT 1 FROM job_outbox AS o
                  WHERE o.id = ? AND o.job_id = j.id
                    AND o.event_type = 'RENDER_REQUESTED'
                    AND o.status = 'SENT'
              )
            RETURNING j.id, j.preset, j.source_bucket,
                      j.source_s3_key, j.worker_claim_token, j.crop_position
            """;

        var rows = jdbcTemplate.query(sql, ps -> {
            ps.setObject(1, claimToken);
            ps.setLong(2, WorkerLeasePolicy.LEASE.getSeconds());
            ps.setObject(3, jobId);
            ps.setInt(4, WorkerProcessingPolicy.MAX_ATTEMPTS);
            ps.setObject(5, eventId);
        }, (rs, index) -> new WorkerJobInput(
            rs.getObject("id", UUID.class),
            VideoPreset.valueOf(rs.getString("preset")),
            rs.getString("source_bucket"),
            rs.getString("source_s3_key"),
            rs.getObject("worker_claim_token", UUID.class),
            rs.getInt("crop_position")
        ));
        return rows.stream().findFirst();
    }

    // Called only after a worker has claimed a job and processing failed.
    // A stale worker cannot release or fail a newer claim.
    public boolean recordFailure(UUID jobId, UUID claimToken, String reason) {
        return recordFailure(jobId, claimToken, FailureCode.UNKNOWN, reason);
    }

    // reason is internal (render_jobs.error); code is what users see once the job is FAILED.
    // A permanent code (see FailureCode.permanent) fails the job now instead of retrying.
    public boolean recordFailure(UUID jobId, UUID claimToken, FailureCode code, String reason) {
        Objects.requireNonNull(jobId);
        Objects.requireNonNull(claimToken);
        Objects.requireNonNull(code);
        String safeReason = reason == null || reason.isBlank()
            ? "Video processing failed"
            : reason.substring(0, Math.min(reason.length(), 300));

        String sql = """
            UPDATE render_jobs SET
                status = CASE WHEN worker_attempt_count >= ? OR ? THEN 'FAILED' ELSE 'PENDING' END,
                error = ?,
                failure_code = ?,
                updated_at = NOW(),
                worker_next_attempt_at = CASE
                    WHEN worker_attempt_count >= ? OR ? THEN worker_next_attempt_at
                    ELSE NOW() + (
                        CASE worker_attempt_count
                            WHEN 1 THEN 30 WHEN 2 THEN 60
                            WHEN 3 THEN 120 WHEN 4 THEN 240
                            ELSE 300
                        END * INTERVAL '1 second'
                    )
                END,
                worker_claim_token = NULL,
                worker_lease_until = NULL
            WHERE id = ? AND status = 'PROCESSING'
              AND worker_claim_token = ? AND worker_lease_until > NOW()
            """;
        return jdbcTemplate.update(sql,
            WorkerProcessingPolicy.MAX_ATTEMPTS,
            code.permanent(),
            safeReason,
            code.name(),
            WorkerProcessingPolicy.MAX_ATTEMPTS,
            code.permanent(),
            jobId, claimToken) == 1;
    }

    // Handles a crash during the last allowed attempt, even if its SQS
    // message has already been moved to the DLQ.
    public int failExpiredExhausted() {
        return jdbcTemplate.update("""
            UPDATE render_jobs SET
                status = 'FAILED',
                error = COALESCE(error, 'Processing attempts exhausted'),
                -- The last attempt crashed or lost its lease without recording a reason.
                failure_code = COALESCE(failure_code, 'PROCESSING_ERROR'),
                updated_at = NOW(),
                worker_claim_token = NULL,
                worker_lease_until = NULL
            WHERE worker_attempt_count >= ?
              AND source_s3_key IS NOT NULL
              AND (
                   (status = 'PROCESSING' AND worker_lease_until <= NOW())
                   OR status = 'PENDING'
              )
            """, WorkerProcessingPolicy.MAX_ATTEMPTS);
    }

    // Use PostgreSQL's clock, not the worker host clock, for deferral.
    public int recommendedVisibilityDelay(UUID jobId) {
        Objects.requireNonNull(jobId);
        String sql = """
            SELECT CASE
              WHEN status = 'PROCESSING' AND worker_lease_until > NOW()
                THEN GREATEST(30, LEAST(900,
                    CEIL(EXTRACT(EPOCH FROM worker_lease_until - NOW()))::integer + 5))
              WHEN status = 'PENDING' AND worker_next_attempt_at > NOW()
                THEN GREATEST(30, LEAST(900,
                    CEIL(EXTRACT(EPOCH FROM worker_next_attempt_at - NOW()))::integer + 5))
              ELSE 60 END AS delay_seconds
            FROM render_jobs WHERE id = ?
            """;
        var results = jdbcTemplate.query(sql, (rs, i) -> rs.getInt("delay_seconds"), jobId);
        return results.isEmpty()
            ? WorkerProcessingPolicy.DEFAULT_REDELIVERY_DELAY_SECONDS
            : results.get(0);
    }
}