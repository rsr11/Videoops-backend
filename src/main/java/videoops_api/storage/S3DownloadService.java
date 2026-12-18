
package videoops_api.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@Profile("local & !worker")
@ConditionalOnProperty(
    name = "videoops.storage.download.enabled",
    havingValue = "true"
)
public class S3DownloadService {

    private static final Duration URL_EXPIRY =
            Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;
    private final S3Presigner presigner;
    private final String bucket;

    public S3DownloadService(
            JdbcTemplate jdbc,
            S3Presigner presigner,
            @Value("${AWS_S3_BUCKET}") String bucket
    ) {
        this.jdbc = jdbc;
        this.presigner = presigner;
        this.bucket = bucket;
    }

    public DownloadUrlResponse createDownloadUrl(UUID jobId) {

        List<OutputRow> rows = jdbc.query("""
            SELECT
                status,
                output_bucket,
                output_s3_key,
                output_size_bytes
            FROM render_jobs
            WHERE id = ?
            """,
            (rs, rowNum) -> new OutputRow(
                rs.getString("status"),
                rs.getString("output_bucket"),
                rs.getString("output_s3_key"),
                rs.getLong("output_size_bytes")
            ),
            jobId
        );

        if (rows.isEmpty()) {
            throw new ResponseStatusException(
                HttpStatus.NOT_FOUND,
                "Job not found"
            );
        }

        OutputRow output = rows.getFirst();

        if (!"COMPLETED".equals(output.status())) {
            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "Job is not completed"
            );
        }

        if (!bucket.equals(output.bucket())
                || output.key() == null
                || output.sizeBytes() <= 0
                || !isValidOutputKey(jobId, output.key())) {

            throw new ResponseStatusException(
                HttpStatus.CONFLICT,
                "Valid cloud output is not available"
            );
        }

        String fileName = "videoops-" + jobId + ".mp4";

        GetObjectRequest getRequest =
            GetObjectRequest.builder()
                .bucket(bucket)
                .key(output.key())
                .responseContentType("video/mp4")
                .responseContentDisposition(
                    "attachment; filename=\"" +
                    fileName + "\""
                )
                .build();

        GetObjectPresignRequest presignRequest =
            GetObjectPresignRequest.builder()
                .signatureDuration(URL_EXPIRY)
                .getObjectRequest(getRequest)
                .build();

        var signed = presigner.presignGetObject(
                presignRequest
        );

        return new DownloadUrlResponse(
            jobId,
            fileName,
            signed.url().toString(),
            signed.expiration(),
            output.sizeBytes()
        );
    }

    private boolean isValidOutputKey(
            UUID jobId,
            String key
    ) {
        String uuidPattern =
            "[0-9a-f]{8}-[0-9a-f]{4}-" +
            "[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

        String pattern =
            "outputs/" + jobId + "/" +
            uuidPattern +
            "/(vertical|square|landscape)\\.mp4";

        return key.matches(pattern);
    }

    record OutputRow(
        String status,
        String bucket,
        String key,
        long sizeBytes
    ) {}

    public record DownloadUrlResponse(
        UUID jobId,
        String fileName,
        String downloadUrl,
        Instant expiresAt,
        long sizeBytes
    ) {}
}
