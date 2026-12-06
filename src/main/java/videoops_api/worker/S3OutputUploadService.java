
package videoops_api.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;

import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
@Profile("worker")
public class S3OutputUploadService {

    private final S3Client s3Client;
    private final String bucket;

    public S3OutputUploadService(
            S3Client s3Client,
            @Value("${AWS_S3_BUCKET}") String bucket
    ) {
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

   public S3UploadedOutput upload(
        UUID jobId,
        UUID claimToken,
        VideoPreset preset,
        Path outputFile
) throws IOException {

        Objects.requireNonNull(jobId);
        Objects.requireNonNull(preset);
        Objects.requireNonNull(outputFile);
        Objects.requireNonNull(claimToken, "Claim token required");

        Path file =
            outputFile.toAbsolutePath().normalize();

        // 1. Validate processed file
        if (!Files.isRegularFile(file)) {
            throw new IOException(
                "Processed video file does not exist"
            );
        }

        long size = Files.size(file);

        if (size <= 0) {
            throw new IOException(
                "Processed video is empty"
            );
        }

        // 2. Generate deterministic S3 object key
       
String objectKey =
    "outputs/" +
    jobId + "/" +
    claimToken + "/" +
    preset.name().toLowerCase(
        Locale.ROOT
    ) + ".mp4";


        // 3. Prepare S3 upload request
        PutObjectRequest request =
            PutObjectRequest.builder()
                .bucket(bucket)
                .key(objectKey)
                .contentType("video/mp4")
                .build();

        // 4. Upload directly from disk
        PutObjectResponse response =
            s3Client.putObject(
                request,
                RequestBody.fromFile(file)
            );

        // 5. Return uploaded object information
        return new S3UploadedOutput(
            bucket,
            objectKey,
            size,
            response.eTag()
        );
    }
}
