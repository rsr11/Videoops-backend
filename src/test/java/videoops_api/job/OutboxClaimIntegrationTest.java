
package videoops_api.job;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class OutboxClaimIntegrationTest {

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
    private OutboxClaimService claimService;

    @Autowired
    private JobOutboxRepository outboxRepository;

    @Autowired
private JdbcTemplate jdbcTemplate;


@BeforeEach
void cleanDatabase() {
    // Safe here: this class uses an isolated
    // PostgreSQL Testcontainers database.
    jdbcTemplate.execute(
        "TRUNCATE TABLE job_outbox, render_jobs CASCADE"
    );
}


@Test
void shouldMarkExpiredFifthAttemptDead() {

    S3ObjectMetadata metadata =
        new S3ObjectMetadata(
            "uploads/" + UUID.randomUUID() + ".mp4",
            1024L,
            "video/mp4",
            "\"test-etag\"",
            Instant.now()
        );

    VideoJob job =
        persistenceService.createJobWithOutbox(
            metadata,
            VideoPreset.VERTICAL,
            "videoops-test-bucket"
        );

    // Simulate four previous attempts
    jdbcTemplate.update(
        """
        UPDATE job_outbox
        SET attempt_count = 4
        WHERE job_id = ?
        """,
        job.id()
    );

    // This is attempt 5
    ClaimedOutboxEvent fifth =
        claimService.claimNext(
            Duration.ofMinutes(2)
        ).orElseThrow();

    assertEquals(5, fifth.attemptCount());

    // Simulate dispatcher crashing and lease expiring
    jdbcTemplate.update(
        """
        UPDATE job_outbox
        SET locked_until =
            NOW() - INTERVAL '1 second'
        WHERE id = ?
        """,
        fifth.eventId()
    );

    // Recovery runs; no sixth attempt is allowed
    assertTrue(
        claimService.claimNext(
            Duration.ofMinutes(2)
        ).isEmpty()
    );

    JobOutboxEntity saved =
        outboxRepository.findByJobId(
            job.id()
        ).orElseThrow();

    assertEquals(
        OutboxStatus.DEAD,
        saved.getStatus()
    );

    assertEquals(5, saved.getAttemptCount());
}



@Test
void shouldReclaimExpiredEventBelowRetryLimit() {

    S3ObjectMetadata metadata =
        new S3ObjectMetadata(
            "uploads/" + UUID.randomUUID() + ".mp4",
            1024L,
            "video/mp4",
            "\"test-etag\"",
            Instant.now()
        );

    VideoJob job =
        persistenceService.createJobWithOutbox(
            metadata,
            VideoPreset.VERTICAL,
            "videoops-test-bucket"
        );

    ClaimedOutboxEvent first =
        claimService.claimNext(
            Duration.ofMinutes(2)
        ).orElseThrow();

    assertEquals(1, first.attemptCount());

    // Expire the first lease
    jdbcTemplate.update(
        """
        UPDATE job_outbox
        SET locked_until =
            NOW() - INTERVAL '1 second'
        WHERE id = ?
        """,
        first.eventId()
    );

    ClaimedOutboxEvent second =
        claimService.claimNext(
            Duration.ofMinutes(2)
        ).orElseThrow();

    // Same event, new attempt
    assertEquals(
        first.eventId(),
        second.eventId()
    );

    assertEquals(2, second.attemptCount());

    JobOutboxEntity saved =
        outboxRepository.findByJobId(
            job.id()
        ).orElseThrow();

    assertEquals(
        OutboxStatus.IN_FLIGHT,
        saved.getStatus()
    );
}

    @Test
    void shouldAllowOnlyOneDispatcherToClaimEvent()
            throws Exception {

        String key =
            "uploads/" + UUID.randomUUID() + ".mp4";

        S3ObjectMetadata metadata =
            new S3ObjectMetadata(
                key,
                1024L,
                "video/mp4",
                "\"test-etag\"",
                Instant.now()
            );

        // Creates job and outbox event
        VideoJob job =
            persistenceService.createJobWithOutbox(
                metadata,
                VideoPreset.VERTICAL,
                "videoops-test-bucket"
            );

        ExecutorService executor =
            Executors.newFixedThreadPool(2);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        Callable<Optional<ClaimedOutboxEvent>> task =
            () -> {
                ready.countDown();

                if (!start.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException(
                        "Synchronization timed out"
                    );
                }

                return claimService.claimNext(
                    Duration.ofMinutes(2)
                );
            };

        try {
            Future<Optional<ClaimedOutboxEvent>> first =
                executor.submit(task);

            Future<Optional<ClaimedOutboxEvent>> second =
                executor.submit(task);

            assertTrue(
                ready.await(5, TimeUnit.SECONDS)
            );

            // Release both workers together
            start.countDown();

            var result1 =
                first.get(30, TimeUnit.SECONDS);

            var result2 =
                second.get(30, TimeUnit.SECONDS);

            int claimedCount =
                (result1.isPresent() ? 1 : 0) +
                (result2.isPresent() ? 1 : 0);

            // Only one dispatcher can claim it
            assertEquals(1, claimedCount);

            ClaimedOutboxEvent claimed =
                result1.orElseGet(result2::orElseThrow);

            assertEquals(
                job.id(),
                claimed.jobId()
            );

            assertEquals(1, claimed.attemptCount());
            assertNotNull(claimed.lockedUntil());

            // Verify PostgreSQL persisted the claim
            JobOutboxEntity saved =
                outboxRepository.findByJobId(
                    job.id()
                ).orElseThrow();

            assertEquals(
                OutboxStatus.IN_FLIGHT,
                saved.getStatus()
            );

            assertEquals(1, saved.getAttemptCount());

            // No event available until lease expires
            assertTrue(
                claimService.claimNext(
                    Duration.ofMinutes(2)
                ).isEmpty()
            );

        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }



@Test
void shouldClaimOnlySpecifiedJob() {

    // Create first job
    VideoJob firstJob = persistenceService
        .createJobWithOutbox(
            new S3ObjectMetadata(
                "uploads/" + UUID.randomUUID() + ".mp4",
                1024L,
                "video/mp4",
                "\"etag-1\"",
                Instant.now()
            ),
            VideoPreset.VERTICAL,
            "videoops-test-bucket"
        );

    // Create second job
    VideoJob secondJob = persistenceService
        .createJobWithOutbox(
            new S3ObjectMetadata(
                "uploads/" + UUID.randomUUID() + ".mp4",
                2048L,
                "video/mp4",
                "\"etag-2\"",
                Instant.now()
            ),
            VideoPreset.SQUARE,
            "videoops-test-bucket"
        );

    // Claim only second job
    ClaimedOutboxEvent claimed =
        claimService.claimForJob(
            secondJob.id(),
            Duration.ofMinutes(2)
        ).orElseThrow();

    assertEquals(
        secondJob.id(),
        claimed.jobId()
    );

    assertEquals(1, claimed.attemptCount());

    // First job must remain untouched
    JobOutboxEntity firstEvent =
        outboxRepository.findByJobId(
            firstJob.id()
        ).orElseThrow();

    assertEquals(
        OutboxStatus.PENDING,
        firstEvent.getStatus()
    );

    // Second job should be IN_FLIGHT
    JobOutboxEntity secondEvent =
        outboxRepository.findByJobId(
            secondJob.id()
        ).orElseThrow();

    assertEquals(
        OutboxStatus.IN_FLIGHT,
        secondEvent.getStatus()
    );

    // The same event cannot be claimed again
    assertTrue(
        claimService.claimForJob(
            secondJob.id(),
            Duration.ofMinutes(2)
        ).isEmpty()
    );
}

}
