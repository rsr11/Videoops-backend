
package videoops_api.worker;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerJobCompletionService {

    private final JdbcTemplate jdbcTemplate;

    public WorkerJobCompletionService(
            JdbcTemplate jdbcTemplate
    ) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean complete(
            UUID jobId,
            UUID eventId,
            UUID claimToken,
            S3UploadedOutput output
    ) {
        Objects.requireNonNull(jobId);
        Objects.requireNonNull(eventId);
        Objects.requireNonNull(claimToken);
        Objects.requireNonNull(output);

        if (output.bucket() == null ||
                output.bucket().isBlank() ||
                output.objectKey() == null ||
                output.objectKey().isBlank() ||
                output.eTag() == null ||
                output.eTag().isBlank() ||
                output.sizeBytes() <= 0) {
            throw new IllegalArgumentException(
                "Invalid uploaded video metadata"
            );
        }

        String sql = """
            UPDATE render_jobs AS j
            SET
                status = 'COMPLETED',
                updated_at = NOW(),
                error = NULL,
                failure_code = NULL,

                output_bucket = ?,
                output_s3_key = ?,
                output_size_bytes = ?,
                output_etag = ?,
                output_uploaded_at = NOW(),

                worker_claim_token = NULL,
                worker_lease_until = NULL

            WHERE j.id = ?
              AND j.status = 'PROCESSING'
              AND j.source_bucket = ?
AND ? = (
    'outputs/' || j.id::text
    || '/' || j.worker_claim_token::text
    || '/' || LOWER(j.preset) || '.mp4'
)

              -- The caller must own this processing attempt.
              AND j.worker_claim_token = ?

              -- Reject completion after the lease expires.
              AND j.worker_lease_until > NOW()

              AND EXISTS (
                  SELECT 1
                  FROM job_outbox AS o
                  WHERE o.id = ?
                    AND o.job_id = j.id
                    AND o.event_type = 'RENDER_REQUESTED'
                    AND o.status = 'SENT'
              )
            """;

        int updated = jdbcTemplate.update(
            sql,
            output.bucket(),
            output.objectKey(),
            output.sizeBytes(),
            output.eTag(),
            jobId,
            output.bucket(),
            output.objectKey(),
            claimToken,
            eventId
        );

        return updated == 1;
    }
}