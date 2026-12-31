package videoops_api.workspace;

import videoops_api.job.FailureCode;
import videoops_api.job.JobStatus;
import videoops_api.plan.Plan;
import videoops_api.plan.PlanCatalog;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.ownership.enabled"}, havingValue = "true")
public class OwnedJobQueryService {
    private static final String SELECT = """
        SELECT j.id, j.preset, j.status, j.created_at, j.updated_at,
               j.source_size_bytes, j.output_bucket, j.output_s3_key,
               j.output_size_bytes, j.worker_attempt_count, j.failure_code, j.crop_position,
               o.status AS dispatch_status, u.original_file_name, ow.plan
        FROM render_jobs j
        JOIN videoops_users ow ON ow.id = j.owner_id
        LEFT JOIN videoops_uploads u
          ON u.bucket = j.source_bucket AND u.object_key = j.source_s3_key AND u.owner_id = j.owner_id
        LEFT JOIN LATERAL (
            SELECT status FROM job_outbox
            WHERE job_id = j.id AND event_type = 'RENDER_REQUESTED'
            ORDER BY created_at DESC, id DESC LIMIT 1
        ) o ON TRUE
        WHERE j.owner_id = ? AND j.source_bucket = ? AND j.source_s3_key IS NOT NULL
          AND j.deleted_at IS NULL
        """;
    private static final String ORDER = " ORDER BY j.created_at DESC, j.id DESC LIMIT ? OFFSET ?";
    private final JdbcTemplate jdbc;
    private final String bucket;
    private final PlanCatalog plans;

    public OwnedJobQueryService(JdbcTemplate jdbc, @Value("${AWS_S3_BUCKET}") String bucket, PlanCatalog plans) {
        this.jdbc = jdbc;
        this.bucket = bucket;
        this.plans = plans;
    }

    public CloudJobResponse getJob(UUID ownerId, UUID jobId) {
        return jdbc.query(SELECT + " AND j.id = ?", mapper(), ownerId, bucket, jobId)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Cloud job not found"));
    }

    public JobPage listJobs(UUID ownerId, JobStatus status, int page, int size) {
        if (page < 0 || page > 1000 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "page must be 0-1000 and size must be 1-100");
        }
        long offset = (long) page * size;
        List<CloudJobResponse> rows = status == null
            ? jdbc.query(SELECT + ORDER, mapper(), ownerId, bucket, size + 1, offset)
            : jdbc.query(SELECT + " AND j.status = ?" + ORDER,
                mapper(), ownerId, bucket, status.name(), size + 1, offset);
        boolean hasNext = rows.size() > size;
        return new JobPage(List.copyOf(rows.subList(0, Math.min(rows.size(), size))),
            page, size, hasNext);
    }

    private RowMapper<CloudJobResponse> mapper() {
        return (rs, rowNum) -> {
            UUID id = rs.getObject("id", UUID.class);
            JobStatus status = JobStatus.valueOf(rs.getString("status"));
            String key = rs.getString("output_s3_key");
            Long outputSize = rs.getObject("output_size_bytes", Long.class);
            boolean ready = status == JobStatus.COMPLETED
                && bucket.equals(rs.getString("output_bucket"))
                && outputSize != null && outputSize > 0 && key != null
                && key.matches("outputs/" + id + "/[0-9a-f]{8}-[0-9a-f]{4}-"
                    + "[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/(vertical|square|landscape)\\.mp4");
            // Only the safe code/message is exposed; render_jobs.error stays internal.
            FailureCode failure = status == JobStatus.FAILED
                ? FailureCode.fromStored(rs.getString("failure_code")) : null;
            // Same rule as RetentionCleanupService: finished time + the plan's retention days.
            // The hourly cleanup deletes the files at its first run after this time.
            OffsetDateTime updatedAt = rs.getObject("updated_at", OffsetDateTime.class);
            OffsetDateTime expiresAt = status == JobStatus.COMPLETED || status == JobStatus.FAILED
                ? updatedAt.plusDays(plans.limits(Plan.fromStored(rs.getString("plan"))).retentionDays()) : null;
            return new CloudJobResponse(id, rs.getString("preset"), status,
                rs.getString("dispatch_status"), rs.getInt("worker_attempt_count"),
                rs.getObject("created_at", OffsetDateTime.class),
                updatedAt,
                rs.getObject("source_size_bytes", Long.class),
                ready ? outputSize : null, ready, rs.getString("original_file_name"),
                failure == null ? null : failure.name(),
                failure == null ? null : failure.message(),
                expiresAt, rs.getInt("crop_position"));
        };
    }

    // sourceFileName is null for jobs created before V15 or uploaded without a usable name.
    // failureCode/failureReason are set only when status is FAILED (UNKNOWN for jobs failed before V17).
    // expiresAt: when a finished job's files will be deleted; null while PENDING or PROCESSING.
    // cropPosition: 0 = left/top, 50 = centre, 100 = right/bottom.
    public record CloudJobResponse(UUID jobId, String preset, JobStatus status,
        String dispatchStatus, int processingAttempts, OffsetDateTime createdAt,
        OffsetDateTime updatedAt, Long sourceSizeBytes, Long outputSizeBytes,
        boolean outputReady, String sourceFileName,
        String failureCode, String failureReason, OffsetDateTime expiresAt, int cropPosition) {}

    public record JobPage(List<CloudJobResponse> items, int page, int size, boolean hasNext) {}
}