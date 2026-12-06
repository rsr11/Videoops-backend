package videoops_api.job;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;
import videoops_api.worker.WorkerJobClaimService;
import videoops_api.worker.WorkerJobCompletionService;
import videoops_api.worker.S3UploadedOutput;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class CloudJobQueryIntegrationTest {
    private static final String BUCKET = "videoops-test-bucket";

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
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
    CloudJobQueryService query;

    @BeforeEach
    void setup() throws java.sql.SQLException {
        // Fail closed before destructive fixture cleanup.
        try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            assertEquals(postgres.getJdbcUrl().split("\\?", 2)[0],
                connection.getMetaData().getURL().split("\\?", 2)[0],
                "Refusing cleanup outside this test container");
        }
        // Testcontainers only; never truncate the Neon development database.
        jdbc.execute("TRUNCATE TABLE job_outbox, render_jobs CASCADE");
        query = new CloudJobQueryService(jdbc, BUCKET);
    }

    private UUID newJob() {
        return persistence.createJobWithOutbox(new S3ObjectMetadata(
            "uploads/" + UUID.randomUUID() + ".mp4", 1024L,
            "video/mp4", "\"test-etag\"", Instant.now()), VideoPreset.VERTICAL, BUCKET).id();
    }

    private UUID completedJob() {
        UUID job = newJob();
        UUID event = outbox.findByJobId(job).orElseThrow().getId();
        jdbc.update("UPDATE job_outbox SET status='SENT', sent_at=NOW(), locked_until=NULL WHERE id=?", event);
        var claim = new WorkerJobClaimService(jdbc).claim(job, event).orElseThrow();
        String key = "outputs/" + job + "/" + claim.claimToken() + "/vertical.mp4";
        assertTrue(new WorkerJobCompletionService(jdbc).complete(job, event, claim.claimToken(),
            new S3UploadedOutput(BUCKET, key, 2048L, "\"output-etag\"")));
        return job;
    }

    @Test void pendingJobIncludesDispatchStatus() {
        UUID job = newJob();
        var result = query.getJob(job);
        assertEquals(job, result.jobId());
        assertEquals("VERTICAL", result.preset());
        assertEquals(JobStatus.PENDING, result.status());
        assertEquals("PENDING", result.dispatchStatus());
        assertEquals(0, result.processingAttempts());
        assertEquals(1024L, result.sourceSizeBytes());
        assertNotNull(result.createdAt());
        assertNotNull(result.updatedAt());
        assertFalse(result.outputReady());
        assertNull(result.outputSizeBytes());
    }

    @Test void completedJobHasDownloadableOutputMetadata() {
        var result = query.getJob(completedJob());
        assertEquals(JobStatus.COMPLETED, result.status());
        assertEquals("SENT", result.dispatchStatus());
        assertEquals(1, result.processingAttempts());
        assertTrue(result.outputReady());
        assertEquals(2048L, result.outputSizeBytes());
    }

    @Test void unknownJobReturns404() {
        var error = assertThrows(ResponseStatusException.class, () -> query.getJob(UUID.randomUUID()));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    }

    @Test void localJobsAreExcluded() {
        UUID local = UUID.randomUUID();
        jdbc.update("INSERT INTO render_jobs(id,preset,status,created_at,updated_at) VALUES (?, 'VERTICAL','PENDING',NOW(),NOW())", local);
        UUID cloud = newJob();
        assertEquals(List.of(cloud), query.listJobs(null,0,10).items().stream().map(CloudJobQueryService.CloudJobResponse::jobId).toList());
        var error = assertThrows(ResponseStatusException.class, () -> query.getJob(local));
        assertEquals(HttpStatus.NOT_FOUND, error.getStatusCode());
    }

    @Test void filtersByRenderStatus() {
        UUID pending = newJob();
        UUID completed = completedJob();
        assertEquals(pending, query.listJobs(JobStatus.PENDING,0,10).items().getFirst().jobId());
        var filtered = query.listJobs(JobStatus.COMPLETED,0,10);
        assertEquals(1, filtered.items().size());
        assertEquals(completed, filtered.items().getFirst().jobId());
    }

    @Test void paginationIsNewestFirstAndReportsHasNext() {
        UUID oldest = newJob(); UUID middle = newJob(); UUID newest = newJob();
        jdbc.update("UPDATE render_jobs SET created_at=NOW()-INTERVAL '3 minutes' WHERE id=?",oldest);
        jdbc.update("UPDATE render_jobs SET created_at=NOW()-INTERVAL '2 minutes' WHERE id=?",middle);
        jdbc.update("UPDATE render_jobs SET created_at=NOW()-INTERVAL '1 minute' WHERE id=?",newest);
        var first = query.listJobs(null,0,2);
        assertEquals(List.of(newest,middle), first.items().stream().map(CloudJobQueryService.CloudJobResponse::jobId).toList());
        assertTrue(first.hasNext());
        var second = query.listJobs(null,1,2);
        assertEquals(List.of(oldest), second.items().stream().map(CloudJobQueryService.CloudJobResponse::jobId).toList());
        assertFalse(second.hasNext());
    }

    @Test void emptyPageIsSuccessful() {
        var page = query.listJobs(null,0,10);
        assertTrue(page.items().isEmpty());
        assertFalse(page.hasNext());
    }

    @Test void rejectsInvalidPagination() {
        assertEquals(HttpStatus.BAD_REQUEST, assertThrows(ResponseStatusException.class, () -> query.listJobs(null,-1,10)).getStatusCode());
        assertThrows(ResponseStatusException.class, () -> query.listJobs(null,1001,10));
        assertThrows(ResponseStatusException.class, () -> query.listJobs(null,0,0));
        assertThrows(ResponseStatusException.class, () -> query.listJobs(null,0,101));
    }

    @Test void deadOutboxIsDistinguishedFromPendingJob() {
        UUID job = newJob();
        jdbc.update("UPDATE job_outbox SET status='DEAD', last_error='internal test error' WHERE job_id=?",job);
        var result = query.getJob(job);
        assertEquals(JobStatus.PENDING, result.status());
        assertEquals("DEAD", result.dispatchStatus());
        assertFalse(result.outputReady());
    }

    @Test void outputFromWrongBucketIsNotDownloadable() {
        UUID job = completedJob();
        var wrongBucketService = new CloudJobQueryService(jdbc, "different-test-bucket");
        var result = wrongBucketService.getJob(job);
        assertEquals(JobStatus.COMPLETED, result.status());
        assertFalse(result.outputReady());
        assertNull(result.outputSizeBytes());
    }
}
