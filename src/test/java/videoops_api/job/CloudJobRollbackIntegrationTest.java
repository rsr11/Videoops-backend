
package videoops_api.job;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class CloudJobRollbackIntegrationTest {

    @Container
    static PostgreSQLContainer postgres =
        new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {
        registry.add(
            "spring.datasource.url",
            postgres::getJdbcUrl
        );

        registry.add(
            "spring.datasource.username",
            postgres::getUsername
        );

        registry.add(
            "spring.datasource.password",
            postgres::getPassword
        );

        registry.add(
            "spring.flyway.url",
            postgres::getJdbcUrl
        );

        registry.add(
            "spring.flyway.user",
            postgres::getUsername
        );

        registry.add(
            "spring.flyway.password",
            postgres::getPassword
        );
    }

    @Autowired
    private CloudJobPersistenceService persistenceService;

    @Autowired
    private VideoJobRepository jobRepository;

    // Simulate failure during outbox insertion
    @MockitoBean
    private JobOutboxRepository outboxRepository;

    @Test
    void shouldRollbackJobWhenOutboxInsertFails() {

        AtomicReference<UUID> jobId =
            new AtomicReference<>();

        doAnswer(invocation -> {

            JobOutboxEntity event =
                invocation.getArgument(0);

            jobId.set(event.getJobId());

            throw new IllegalStateException(
                "Simulated outbox insertion failure"
            );

        }).when(outboxRepository)
          .save(any(JobOutboxEntity.class));

        S3ObjectMetadata metadata =
            new S3ObjectMetadata(
                "uploads/" + UUID.randomUUID() + ".mp4",
                1024L,
                "video/mp4",
                "\"test-etag\"",
                Instant.now()
            );

        // Outbox failure should propagate
        assertThrows(
            IllegalStateException.class,
            () -> persistenceService.createJobWithOutbox(
                metadata,
                VideoPreset.VERTICAL,
                "videoops-test-bucket"
            )
        );

        assertNotNull(jobId.get());

        // Verify the job was rolled back
        assertFalse(
            jobRepository.existsById(jobId.get()),
            "Job must not exist after transaction rollback"
        );

        verify(outboxRepository)
            .save(any(JobOutboxEntity.class));
    }
}
