
package videoops_api.job;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

@Service
public class CloudJobPersistenceService {

    private final VideoJobRepository jobRepository;
    private final JobOutboxRepository outboxRepository;

    public CloudJobPersistenceService(
            VideoJobRepository jobRepository,
            JobOutboxRepository outboxRepository
    ) {
        this.jobRepository = jobRepository;
        this.outboxRepository = outboxRepository;
    }

    @Transactional
    public VideoJob createJobWithOutbox(
            S3ObjectMetadata metadata,
            VideoPreset preset,
            String bucket
    ) {
        Instant now = Instant.now();

        // 1. Create domain job
        VideoJob job = new VideoJob(
            UUID.randomUUID(),
            preset,
            JobStatus.PENDING,
            now,
            now,
            null
        );

        // 2. Create database entity
        VideoJobEntity entity =
                new VideoJobEntity(job);

        // 3. Attach verified S3 metadata
        entity.attachS3Source(
            bucket,
            metadata.objectKey(),
            metadata.sizeBytes(),
            metadata.contentType(),
            metadata.eTag(),
            OffsetDateTime.now(ZoneOffset.UTC)
        );

        // 4. Save job
        jobRepository.saveAndFlush(entity);

        // 5. Create outbox event
        JobOutboxEntity event =
                new JobOutboxEntity(job.id());

        // 6. Save event in same transaction
        outboxRepository.save(event);

        return job;
    }
}
