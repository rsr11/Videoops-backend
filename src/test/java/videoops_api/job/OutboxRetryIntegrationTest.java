
package videoops_api.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class OutboxRetryIntegrationTest {

    @Container
    static PostgreSQLContainer postgres =
        new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {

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
    private OutboxClaimService claimService;

    @Autowired
    private OutboxRetryService retryService;

    @Autowired
    private JobOutboxRepository outboxRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.execute(
            "TRUNCATE TABLE job_outbox, render_jobs CASCADE"
        );
    }

    private VideoJob createCloudJob() {

        S3ObjectMetadata metadata =
            new S3ObjectMetadata(
                "uploads/" + UUID.randomUUID() + ".mp4",
                1024L,
                "video/mp4",
                "\"test-etag\"",
                Instant.now()
            );

        return persistenceService.createJobWithOutbox(
            metadata,
            VideoPreset.VERTICAL,
            "videoops-test-bucket"
        );
    }

    @Test
    void shouldScheduleRetryAfterFirstFailure() {

        VideoJob job = createCloudJob();

        ClaimedOutboxEvent claimed =
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).orElseThrow();

        assertTrue(
            retryService.recordFailure(
                claimed,
                "SQS unavailable"
            )
        );

        JobOutboxEntity event =
            outboxRepository.findByJobId(
                job.id()
            ).orElseThrow();

        assertEquals(
            OutboxStatus.PENDING,
            event.getStatus()
        );

        assertEquals(1, event.getAttemptCount());

        assertTrue(
            event.getNextAttemptAt().isAfter(
                OffsetDateTime.now(ZoneOffset.UTC)
            )
        );

        // Retry is not immediately eligible
        assertTrue(
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).isEmpty()
        );
    }

    @Test
    void shouldMarkDeadAfterFiveAttempts() {

        VideoJob job = createCloudJob();

        // Simulate four previous attempts
        jdbcTemplate.update(
            """
            UPDATE job_outbox
            SET attempt_count = 4
            WHERE job_id = ?
            """,
            job.id()
        );

        ClaimedOutboxEvent claimed =
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).orElseThrow();

        assertEquals(5, claimed.attemptCount());

        assertTrue(
            retryService.recordFailure(
                claimed,
                "SQS unavailable"
            )
        );

        JobOutboxEntity event =
            outboxRepository.findByJobId(
                job.id()
            ).orElseThrow();

        assertEquals(
            OutboxStatus.DEAD,
            event.getStatus()
        );

        assertEquals(5, event.getAttemptCount());

        assertTrue(
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).isEmpty()
        );
    }

    @Test
    void shouldRejectStaleDispatcherFailureUpdate() {

        VideoJob job = createCloudJob();

        ClaimedOutboxEvent first =
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).orElseThrow();

        // Simulate an expired lease
        jdbcTemplate.update(
            """
            UPDATE job_outbox
            SET locked_until = NOW() -
                INTERVAL '1 second'
            WHERE id = ?
            """,
            first.eventId()
        );

        // Another dispatcher reclaims it
        ClaimedOutboxEvent second =
            claimService.claimNext(
                Duration.ofMinutes(2)
            ).orElseThrow();

        assertEquals(2, second.attemptCount());

        // First dispatcher must not overwrite new claim
        assertFalse(
            retryService.recordFailure(
                first,
                "Old dispatcher failure"
            )
        );

        JobOutboxEntity event =
            outboxRepository.findByJobId(
                job.id()
            ).orElseThrow();

        assertEquals(
            OutboxStatus.IN_FLIGHT,
            event.getStatus()
        );

        assertEquals(2, event.getAttemptCount());
    }
}
