
package videoops_api.storage;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

@Service
@Profile("local")
public class S3MetadataService {

    private final S3Client s3Client;
    private final String bucket;

    public S3MetadataService(
            S3Client s3Client,
            @Value("${AWS_S3_BUCKET}") String bucket
    ) {
        this.s3Client = s3Client;
        this.bucket = bucket;
    }

    public S3ObjectMetadata getMetadata(String objectKey) {

        if (objectKey == null ||
                !objectKey.matches(
                    "uploads/[0-9a-fA-F-]{36}\\.mp4"
                )) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid upload object key"
            );
        }

        try {
            HeadObjectRequest request =
                HeadObjectRequest.builder()
                    .bucket(bucket)
                    .key(objectKey)
                    .build();

            HeadObjectResponse response =
                s3Client.headObject(request);

            return new S3ObjectMetadata(
                objectKey,
                response.contentLength(),
                response.contentType(),
                response.eTag(),
                response.lastModified()
            );

        } catch (S3Exception e) {

            if (e.statusCode() == 404) {
                throw new ResponseStatusException(
                    HttpStatus.NOT_FOUND,
                    "Uploaded video not found"
                );
            }

            throw e;
        }
    }
}
