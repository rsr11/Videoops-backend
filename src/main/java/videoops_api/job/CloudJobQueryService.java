package videoops_api.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Service
@Profile("local & !worker")
@ConditionalOnProperty(name = "videoops.jobs.query.enabled", havingValue = "true")
public class CloudJobQueryService {
    private static final String SELECT = """
        SELECT j.id, j.preset, j.status, j.created_at, j.updated_at,
               j.source_size_bytes, j.output_bucket, j.output_s3_key,
               j.output_size_bytes, j.worker_attempt_count,
               o.status AS dispatch_status
        FROM render_jobs j
        LEFT JOIN LATERAL (
            SELECT status FROM job_outbox
            WHERE job_id = j.id AND event_type = 'RENDER_REQUESTED'
            ORDER BY created_at DESC, id DESC LIMIT 1
        ) o ON TRUE
        WHERE j.source_bucket IS NOT NULL AND j.source_s3_key IS NOT NULL
        """;
    private static final String ORDER = " ORDER BY j.created_at DESC, j.id DESC LIMIT ? OFFSET ?";
    private final JdbcTemplate jdbc;
    private final String bucket;

    public CloudJobQueryService(JdbcTemplate jdbc, @Value("${AWS_S3_BUCKET}") String bucket) {
        this.jdbc = jdbc;
        this.bucket = bucket;
    }

    public CloudJobResponse getJob(UUID jobId) {
        return jdbc.query(SELECT + " AND j.id = ?", mapper(), jobId)
            .stream().findFirst().orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "Cloud job not found"));
    }

    public JobPage listJobs(JobStatus status, int page, int size) {
        if (page < 0 || page > 1000 || size < 1 || size > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                "page must be 0-1000 and size must be 1-100");
        }
        long offset = (long) page * size;
        List<CloudJobResponse> rows = status == null
            ? jdbc.query(SELECT + ORDER, mapper(), size + 1, offset)
            : jdbc.query(SELECT + " AND j.status = ?" + ORDER,
                mapper(), status.name(), size + 1, offset);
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
            return new CloudJobResponse(id, rs.getString("preset"), status,
                rs.getString("dispatch_status"), rs.getInt("worker_attempt_count"),
                rs.getObject("created_at", OffsetDateTime.class),
                rs.getObject("updated_at", OffsetDateTime.class),
                rs.getObject("source_size_bytes", Long.class),
                ready ? outputSize : null, ready);
        };
    }

    public record CloudJobResponse(UUID jobId, String preset, JobStatus status,
        String dispatchStatus, int processingAttempts, OffsetDateTime createdAt,
        OffsetDateTime updatedAt, Long sourceSizeBytes, Long outputSizeBytes,
        boolean outputReady) {}

    public record JobPage(List<CloudJobResponse> items, int page, int size, boolean hasNext) {}
}
