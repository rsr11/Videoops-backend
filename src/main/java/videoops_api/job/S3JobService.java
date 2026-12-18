
package videoops_api.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import videoops_api.storage.S3MetadataService;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

@Service
@Profile("local")
public class S3JobService {

    private static final long MAX_VIDEO_SIZE =
            500L * 1024 * 1024;

    private final S3MetadataService metadataService;
    private final CloudJobPersistenceService persistenceService;
    private final String bucket;

    public S3JobService(
            S3MetadataService metadataService,
            CloudJobPersistenceService persistenceService,
            @Value("${AWS_S3_BUCKET}") String bucket
    ) {
        this.metadataService = metadataService;
        this.persistenceService = persistenceService;
        this.bucket = bucket;
    }

    public VideoJob createJob(
            String objectKey,
            VideoPreset preset
    ) {

        if (preset == null) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Video preset is required"
            );
        }

        // Step 1: Verify video exists in S3
        S3ObjectMetadata metadata =
                metadataService.getMetadata(objectKey);

        // Step 2: Validate file size
        if (metadata.sizeBytes() <= 0 ||
                metadata.sizeBytes() > MAX_VIDEO_SIZE) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Invalid video size"
            );
        }

        // Step 3: Validate declared content type
        if (!"video/mp4".equals(metadata.contentType())) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Only MP4 videos are supported"
            );
        }

        // Step 4: Validate ETag
        if (metadata.eTag() == null ||
                metadata.eTag().isBlank()) {
            throw new ResponseStatusException(
                HttpStatus.BAD_REQUEST,
                "Missing S3 object ETag"
            );
        }

        // Step 5: Save job + outbox in one transaction
        return persistenceService.createJobWithOutbox(
            metadata,
            preset,
            bucket
        );
    }
}
