package videoops_api.workspace;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import videoops_api.quota.QuotaService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;
import videoops_api.storage.S3ObjectMetadata;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.ownership.enabled"}, havingValue = "true")
public class OwnedStorageService {
    public static final long MAX_BYTES = 100L * 1024 * 1024;
    private static final Duration URL_TTL = Duration.ofMinutes(5);
    private final JdbcTemplate jdbc;
    private final S3Presigner presigner;
    private final S3Client s3;
    private final String bucket;
    private final ObjectProvider<QuotaService> quota;

    public OwnedStorageService(JdbcTemplate jdbc, S3Presigner presigner, S3Client s3,
                               @Value("${AWS_S3_BUCKET}") String bucket, ObjectProvider<QuotaService> quota) {
        this.jdbc = jdbc; this.presigner = presigner; this.s3 = s3; this.bucket = bucket; this.quota = quota;
    }

    @org.springframework.transaction.annotation.Transactional
    public UploadResponse createUpload(UUID owner, long size, String rawFileName) {
        if (size < 1 || size > MAX_BYTES) throw error(HttpStatus.BAD_REQUEST, "Invalid upload size");
        String fileName = FileNames.sanitize(rawFileName);
        quota.ifAvailable(q -> q.reserveUpload(owner,size));
        String key = "uploads/" + UUID.randomUUID() + ".mp4";
        var request = PutObjectRequest.builder().bucket(bucket).key(key)
            .contentType("video/mp4").contentLength(size).ifNoneMatch("*").build();
        var signed = presigner.presignPutObject(PutObjectPresignRequest.builder()
            .signatureDuration(URL_TTL).putObjectRequest(request).build());
        Map<String, List<String>> headers = new TreeMap<>();
        signed.signedHeaders().forEach((name, values) -> {
            if (!name.equalsIgnoreCase("host")) headers.put(name.toLowerCase(Locale.ROOT), List.copyOf(values));
        });
        // Never issue a URL that allows overwriting an existing upload.
        if (!List.of("*").equals(headers.get("if-none-match"))) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "Conditional upload signing unavailable");
        }
        // Always tell the client to send the declared content type.
        headers.putIfAbsent("content-type", List.of("video/mp4"));
        jdbc.update("""
            INSERT INTO videoops_uploads (object_key,bucket,owner_id,expected_size_bytes,upload_url_expires_at,original_file_name)
            VALUES (?,?,?,?,?,?)
            """, key, bucket, owner, size, signed.expiration().atOffset(ZoneOffset.UTC), fileName);
        return new UploadResponse(key, signed.url().toString(), signed.expiration(), Map.copyOf(headers));
    }

    // Ownership is checked before calling AWS. A foreign key independently enforces the same relationship.
    @org.springframework.transaction.annotation.Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public S3ObjectMetadata verifiedSource(UUID owner, String key) {
        var sizes = jdbc.query("""
            SELECT expected_size_bytes FROM videoops_uploads
            WHERE owner_id=? AND object_key=? AND bucket=? AND retired_at IS NULL
            FOR UPDATE
            """, (rs,n) -> rs.getLong(1), owner, key, bucket);
        if (sizes.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Upload not found");
        HeadObjectResponse head;
        try {
            head = s3.headObject(HeadObjectRequest.builder().bucket(bucket).key(key).build());
        } catch (S3Exception e) {
            if (e.statusCode() == 404 || e.statusCode() == 403)
                throw error(HttpStatus.CONFLICT, "Upload not available or unreadable");
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "Storage unavailable");
        } catch (software.amazon.awssdk.core.exception.SdkClientException e) {
            throw error(HttpStatus.SERVICE_UNAVAILABLE, "Storage unavailable");
        }
        Long size = head.contentLength();
        if (size == null || size < 1 || size > MAX_BYTES || !size.equals(sizes.getFirst())
                || !"video/mp4".equalsIgnoreCase(head.contentType()) || head.eTag() == null || head.eTag().isBlank()) {
            throw error(HttpStatus.CONFLICT, "Uploaded object does not match its registered metadata");
        }
        return new S3ObjectMetadata(key, size, head.contentType(), head.eTag(), Instant.now());
    }

    public DownloadResponse download(UUID owner, UUID jobId) {
        var rows = jdbc.query("""
            SELECT j.status,j.output_bucket,j.output_s3_key,j.output_size_bytes,j.preset,u.original_file_name
            FROM render_jobs j
            LEFT JOIN videoops_uploads u
              ON u.bucket=j.source_bucket AND u.object_key=j.source_s3_key AND u.owner_id=j.owner_id
            WHERE j.owner_id=? AND j.id=? AND j.source_bucket=? AND j.deleted_at IS NULL
            """, (rs,n) -> new Output(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4),
                rs.getString(5),rs.getString(6)), owner,jobId,bucket);
        if (rows.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Job not found");
        var row = rows.getFirst();
        if (!"COMPLETED".equals(row.status()) || !bucket.equals(row.bucket()) || row.size() <= 0
            || row.key() == null || !row.key().matches("outputs/" + jobId + "/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/(vertical|square|landscape)\\.mp4")) {
            throw error(HttpStatus.CONFLICT, "Valid completed output not available");
        }
        String name = FileNames.downloadName(row.fileName(), row.preset(), jobId);
        var request = GetObjectRequest.builder().bucket(bucket).key(row.key())
            .responseContentType("video/mp4").responseContentDisposition(FileNames.contentDisposition(name, jobId)).build();
        var signed = presigner.presignGetObject(GetObjectPresignRequest.builder().signatureDuration(URL_TTL).getObjectRequest(request).build());
        return new DownloadResponse(jobId,name,signed.url().toString(),signed.expiration(),row.size());
    }

    private static ResponseStatusException error(HttpStatus code, String message) {
        return new ResponseStatusException(code,message);
    }
    private record Output(String status,String bucket,String key,long size,String preset,String fileName) {}
    public record UploadResponse(String objectKey,String uploadUrl,Instant expiresAt,Map<String,List<String>> requiredHeaders) {
        @Override public String toString() { return "UploadResponse[redacted URL]"; }
    }
    public record DownloadResponse(UUID jobId,String fileName,String downloadUrl,Instant expiresAt,long sizeBytes) {
        @Override public String toString() { return "DownloadResponse[redacted URL]"; }
    }
}