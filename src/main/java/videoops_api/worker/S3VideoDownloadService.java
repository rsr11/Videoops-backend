
package videoops_api.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import software.amazon.awssdk.core.sync.ResponseTransformer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

@Service
@Profile("worker")
public class S3VideoDownloadService {

    private static final Pattern UPLOAD_KEY =
        Pattern.compile(
            "^uploads/[0-9a-fA-F]{8}-" +
            "[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-" +
            "[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\\.mp4$"
        );

    private final S3Client s3Client;
    private final String bucket;

    public S3VideoDownloadService(
            S3Client s3Client,
            @Value("${AWS_S3_BUCKET}") String bucket
    ) {
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

    public Path download(
            String objectKey,
            Path destination
    ) throws IOException {

        Objects.requireNonNull(destination);

        if (objectKey == null ||
                !UPLOAD_KEY.matcher(objectKey).matches()) {
            throw new IllegalArgumentException(
                "Invalid S3 video object key"
            );
        }

        Path target =
            destination.toAbsolutePath().normalize();

        // Prepare worker's local directory
        Files.createDirectories(target.getParent());

        if (Files.exists(target)) {
            throw new FileAlreadyExistsException(
                target.toString()
            );
        }

        GetObjectRequest request =
            GetObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .build();

        try {
            // Stream S3 video directly to disk
            s3Client.getObject(
                request,
                ResponseTransformer.toFile(target)
            );

            return target;

        } catch (RuntimeException e) {

            // Remove partially downloaded file
            try {
                Files.deleteIfExists(target);
            } catch (IOException cleanupError) {
                e.addSuppressed(cleanupError);
            }

            throw e;
        }
    }
}
