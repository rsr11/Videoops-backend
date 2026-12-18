package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import videoops_api.job.CloudJobPersistenceService;
import videoops_api.job.JobOutboxRepository;
import videoops_api.job.JobRecoveryService;
import videoops_api.job.VideoJob;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class WorkerRetryIntegrationTest {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void postgresProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired CloudJobPersistenceService persistence;
    @Autowired JobOutboxRepository outbox;
    @Autowired JobRecoveryService startupRecovery;
    WorkerJobClaimService claims;

    @BeforeEach
    void setup() {
        // Testcontainers only; NEVER run this cleanup on Neon.
        jdbc.execute("TRUNCATE TABLE job_outbox, render_jobs CASCADE");
        claims = new WorkerJobClaimService(jdbc);
    }

    private VideoJob newJob() {
        VideoJob job = persistence.createJobWithOutbox(
            new S3ObjectMetadata("uploads/" + UUID.randomUUID() + ".mp4",
                1024L, "video/mp4", "\"etag\"", Instant.now()),
            VideoPreset.VERTICAL, "videoops-test-bucket");
        UUID event = outbox.findByJobId(job.id()).orElseThrow().getId();
        jdbc.update("""
            UPDATE job_outbox SET status='SENT', sent_at=NOW(), locked_until=NULL WHERE id=?
            """, event);
        return job;
    }

    private UUID eventId(VideoJob job) {
        return outbox.findByJobId(job.id()).orElseThrow().getId();
    }

    @Test
    void failedAttemptIsPendingWithBackoffAndCannotBeClaimedImmediately() {
        VideoJob job = newJob();
        UUID event = eventId(job);
        WorkerJobInput first = claims.claim(job.id(), event).orElseThrow();

        assertTrue(claims.recordFailure(job.id(), first.claimToken(), "Simulated FFmpeg error"));
        var row = jdbc.queryForMap("""
            SELECT status, error, worker_claim_token, worker_lease_until,
                   worker_attempt_count, worker_next_attempt_at > NOW() AS delayed
            FROM render_jobs WHERE id=?
            """, job.id());
        assertEquals("PENDING", row.get("status"));
        assertEquals(1, ((Number) row.get("worker_attempt_count")).intValue());
        assertNull(row.get("worker_claim_token"));
        assertNull(row.get("worker_lease_until"));
        assertEquals(Boolean.TRUE, row.get("delayed"));
        assertTrue(claims.claim(job.id(), event).isEmpty());

        // Simulate expiry of the retry delay without sleeping.
        jdbc.update("UPDATE render_jobs SET worker_next_attempt_at=NOW()-INTERVAL '1 second' WHERE id=?", job.id());
        WorkerJobInput second = claims.claim(job.id(), event).orElseThrow();
        assertNotEquals(first.claimToken(), second.claimToken());
    }

    @Test
    void fifthProcessingFailureBecomesTerminalFailed() {
        VideoJob job = newJob();
        jdbc.update("UPDATE render_jobs SET worker_attempt_count=4 WHERE id=?", job.id());
        WorkerJobInput attempt = claims.claim(job.id(), eventId(job)).orElseThrow();
        assertTrue(claims.recordFailure(job.id(), attempt.claimToken(), "failed"));
        assertEquals("FAILED", jdbc.queryForObject(
            "SELECT status FROM render_jobs WHERE id=?", String.class, job.id()));
        assertTrue(claims.claim(job.id(), eventId(job)).isEmpty());
    }

    @Test
    void crashedFifthAttemptIsMarkedFailedAfterLeaseExpires() {
        VideoJob job = newJob();
        jdbc.update("UPDATE render_jobs SET worker_attempt_count=4 WHERE id=?", job.id());
        WorkerJobInput fifth = claims.claim(job.id(), eventId(job)).orElseThrow();
        assertNotNull(fifth.claimToken());
        jdbc.update("UPDATE render_jobs SET worker_lease_until=NOW()-INTERVAL '1 second' WHERE id=?", job.id());
        assertEquals(1, claims.failExpiredExhausted());
        assertEquals("FAILED", jdbc.queryForObject(
            "SELECT status FROM render_jobs WHERE id=?", String.class, job.id()));
        assertTrue(claims.claim(job.id(), eventId(job)).isEmpty());
    }

    @Test
    void staleWorkerCannotReleaseNewWorkersClaim() {
        VideoJob job = newJob();
        UUID event = eventId(job);
        WorkerJobInput first = claims.claim(job.id(), event).orElseThrow();
        jdbc.update("UPDATE render_jobs SET worker_lease_until=NOW()-INTERVAL '1 second' WHERE id=?", job.id());
        WorkerJobInput second = claims.claim(job.id(), event).orElseThrow();
        assertFalse(claims.recordFailure(job.id(), first.claimToken(), "stale failure"));
        assertEquals(second.claimToken(), jdbc.queryForObject(
            "SELECT worker_claim_token FROM render_jobs WHERE id=?",
            UUID.class, job.id()));
    }
    @Test
    void apiStartupRecoveryMustNotFailCloudJobs() {
        VideoJob job = newJob();
        startupRecovery.markIncompleteJobsFailed();
        assertEquals("PENDING", jdbc.queryForObject(
            "SELECT status FROM render_jobs WHERE id=?", String.class, job.id()));
    }

}
