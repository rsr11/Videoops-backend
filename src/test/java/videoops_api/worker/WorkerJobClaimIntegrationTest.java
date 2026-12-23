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
import videoops_api.job.JobOutboxEntity;
import videoops_api.job.JobOutboxRepository;
import videoops_api.job.JobStatus;
import videoops_api.job.VideoJob;
import videoops_api.job.VideoJobRepository;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class WorkerJobClaimIntegrationTest {

    @Container
    static PostgreSQLContainer postgres =
        new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource
    static void configureDatabase(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CloudJobPersistenceService persistenceService;

    @Autowired
    private JobOutboxRepository outboxRepository;

    @Autowired
    private VideoJobRepository jobRepository;

    private WorkerJobClaimService claimService;
    private WorkerJobCompletionService completionService;
    private WorkerJobLeaseService leaseService;

    @BeforeEach
    void setUp() {
        // Only run this cleanup against the isolated Testcontainers database.
        jdbcTemplate.execute(
            "TRUNCATE TABLE job_outbox, render_jobs CASCADE"
        );

        // All three services have @Profile("worker"), so instantiate them
        // directly while these database tests run under @ActiveProfiles("test").
        claimService = new WorkerJobClaimService(jdbcTemplate);
        completionService = new WorkerJobCompletionService(jdbcTemplate);
        leaseService = new WorkerJobLeaseService(jdbcTemplate);
    }

    private VideoJob createCloudJob() {
        return persistenceService.createJobWithOutbox(
            new S3ObjectMetadata(
                "uploads/" + UUID.randomUUID() + ".mp4",
                1024L,
                "video/mp4",
                "\"test-etag\"",
                Instant.now()
            ),
            VideoPreset.VERTICAL,
            "videoops-test-bucket"
        );
    }


private void expireWorkerLease(UUID jobId) {

    jdbcTemplate.update(
        """
        UPDATE render_jobs
        SET worker_lease_until =
            NOW() - INTERVAL '1 second'
        WHERE id = ?
        """,
        jobId
    );
}


    private UUID markEventSent(UUID jobId) {
        JobOutboxEntity event = outboxRepository.findByJobId(jobId)
            .orElseThrow();

        jdbcTemplate.update(
            """
            UPDATE job_outbox
            SET status = 'SENT',
                sent_at = NOW(),
                locked_until = NULL
            WHERE id = ?
            """,
            event.getId()
        );

        return event.getId();
    }

    private S3UploadedOutput validOutput(UUID jobId, UUID claimToken) {
        return new S3UploadedOutput(
            "videoops-test-bucket",
            "outputs/" + jobId + "/" + claimToken + "/vertical.mp4",
            2_500_000L,
            "\"output-etag\""
        );
    }


    private OffsetDateTime getWorkerLeaseUntil(UUID jobId) {
        return jdbcTemplate.queryForObject(
            """
            SELECT worker_lease_until
            FROM render_jobs
            WHERE id = ?
            """,
            (rs, rowNum) -> rs.getObject(1, OffsetDateTime.class),
            jobId
        );
    }

    @Test
    void shouldRenewLeaseForCurrentOwner() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed =
            claimService.claim(job.id(), eventId)
                .orElseThrow();

        // Simulate the lease approaching expiration.
        jdbcTemplate.update(
            """
            UPDATE render_jobs
            SET worker_lease_until =
                NOW() + INTERVAL '30 seconds'
            WHERE id = ?
            """,
            job.id()
        );

        OffsetDateTime oldLease =
            getWorkerLeaseUntil(job.id());

        boolean renewed = leaseService.renew(
            job.id(),
            claimed.claimToken()
        );

        assertTrue(renewed);

        OffsetDateTime newLease =
            getWorkerLeaseUntil(job.id());

        assertTrue(
            newLease.isAfter(oldLease.plusMinutes(8))
        );

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id())
                .orElseThrow()
                .getStatus()
        );
    }

    @Test
    void shouldClaimDispatchedCloudJob() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        assertEquals(job.id(), claimed.jobId());
        assertEquals(VideoPreset.VERTICAL, claimed.preset());
        assertEquals("videoops-test-bucket", claimed.sourceBucket());
        assertTrue(claimed.sourceKey().startsWith("uploads/"));
        assertNotNull(claimed.claimToken());

        var saved = jdbcTemplate.queryForMap(
            """
            SELECT status, worker_claim_token,
                   worker_lease_until, worker_attempt_count
            FROM render_jobs
            WHERE id = ?
            """,
            job.id()
        );

        assertEquals("PROCESSING", saved.get("status"));
        assertEquals(claimed.claimToken(), saved.get("worker_claim_token"));
        assertNotNull(saved.get("worker_lease_until"));
        assertEquals(1, ((Number) saved.get("worker_attempt_count")).intValue());
    }

    @Test
    void shouldNotClaimEventBeforeDispatchCompletes() {
        VideoJob job = createCloudJob();
        UUID eventId = outboxRepository.findByJobId(job.id())
            .orElseThrow()
            .getId();

        assertTrue(claimService.claim(job.id(), eventId).isEmpty());
        assertEquals(
            JobStatus.PENDING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldNotClaimSameJobTwice() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        assertTrue(claimService.claim(job.id(), eventId).isPresent());
        assertTrue(claimService.claim(job.id(), eventId).isEmpty());

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldRejectWrongEventId() {
        VideoJob job = createCloudJob();
        markEventSent(job.id());

        assertTrue(claimService.claim(job.id(), UUID.randomUUID()).isEmpty());
        assertEquals(
            JobStatus.PENDING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldSaveOutputMetadataAndCompleteJob() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();
        S3UploadedOutput output = validOutput(job.id(), claimed.claimToken());

        boolean completed = completionService.complete(
            job.id(), eventId, claimed.claimToken(), output
        );

        assertTrue(completed);

        var saved = jdbcTemplate.queryForMap(
            """
            SELECT status, output_bucket, output_s3_key,
                   output_size_bytes, output_etag, output_uploaded_at,
                   worker_claim_token, worker_lease_until
            FROM render_jobs
            WHERE id = ?
            """,
            job.id()
        );

        assertEquals("COMPLETED", saved.get("status"));
        assertEquals(output.bucket(), saved.get("output_bucket"));
        assertEquals(output.objectKey(), saved.get("output_s3_key"));
        assertEquals(
            output.sizeBytes(),
            ((Number) saved.get("output_size_bytes")).longValue()
        );
        assertEquals(output.eTag(), saved.get("output_etag"));
        assertNotNull(saved.get("output_uploaded_at"));
        assertNull(saved.get("worker_claim_token"));
        assertNull(saved.get("worker_lease_until"));

        // A completed job cannot be completed twice, even with the same token.
        assertFalse(completionService.complete(
            job.id(), eventId, claimed.claimToken(), output
        ));
    }

    @Test
    void shouldNotCompletePendingJob() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        // Pending jobs do not have a claim token yet.
        S3UploadedOutput output = validOutput(job.id(), UUID.randomUUID());

        assertFalse(completionService.complete(
            job.id(), eventId, UUID.randomUUID(), output
        ));

        assertEquals(
            JobStatus.PENDING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldRejectCompletionWithWrongEventId() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        assertFalse(completionService.complete(
            job.id(), UUID.randomUUID(), claimed.claimToken(), validOutput(job.id(), claimed.claimToken())
        ));

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldRejectWrongOutputObjectKey() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        S3UploadedOutput wrongOutput = new S3UploadedOutput(
            "videoops-test-bucket",
            "outputs/" + UUID.randomUUID() + "/vertical.mp4",
            1024L,
            "\"etag\""
        );

        assertFalse(completionService.complete(
            job.id(), eventId, claimed.claimToken(), wrongOutput
        ));

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldRejectCompletionWithWrongClaimToken() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        assertNotNull(claimed.claimToken());
        assertFalse(completionService.complete(
            job.id(), eventId, UUID.randomUUID(), validOutput(job.id(), claimed.claimToken())
        ));

        var saved = jdbcTemplate.queryForMap(
            """
            SELECT status, output_s3_key, worker_claim_token
            FROM render_jobs
            WHERE id = ?
            """,
            job.id()
        );

        assertEquals("PROCESSING", saved.get("status"));
        assertNull(saved.get("output_s3_key"));
        assertEquals(claimed.claimToken(), saved.get("worker_claim_token"));
    }

    @Test
    void shouldRejectCompletionAfterLeaseExpires() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        jdbcTemplate.update(
            """
            UPDATE render_jobs
            SET worker_lease_until = NOW() - INTERVAL '1 second'
            WHERE id = ?
            """,
            job.id()
        );

        assertFalse(completionService.complete(
            job.id(), eventId, claimed.claimToken(), validOutput(job.id(), claimed.claimToken())
        ));

        var saved = jdbcTemplate.queryForMap(
            """
            SELECT status, output_s3_key
            FROM render_jobs
            WHERE id = ?
            """,
            job.id()
        );

        assertEquals("PROCESSING", saved.get("status"));
        assertNull(saved.get("output_s3_key"));
    }


    @Test
    void shouldRejectRenewalWithWrongClaimToken() {

        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed =
            claimService.claim(job.id(), eventId)
                .orElseThrow();

        OffsetDateTime oldLease =
            getWorkerLeaseUntil(job.id());

        boolean renewed = leaseService.renew(
            job.id(),
            UUID.randomUUID()
        );

        assertFalse(renewed);

        assertEquals(
            oldLease,
            getWorkerLeaseUntil(job.id())
        );

        assertNotNull(claimed.claimToken());
    }


    @Test
    void shouldRejectRenewalAfterLeaseExpires() {

        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed =
            claimService.claim(job.id(), eventId)
                .orElseThrow();

        // Simulate worker heartbeat stopping.
        jdbcTemplate.update(
            """
            UPDATE render_jobs
            SET worker_lease_until =
                NOW() - INTERVAL '1 second'
            WHERE id = ?
            """,
            job.id()
        );

        boolean renewed = leaseService.renew(
            job.id(),
            claimed.claimToken()
        );

        assertFalse(renewed);

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id())
                .orElseThrow()
                .getStatus()
        );
    }


    @Test
    void shouldRejectRenewalAfterJobCompleted() {

        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed =
            claimService.claim(job.id(), eventId)
                .orElseThrow();

        S3UploadedOutput output =
            new S3UploadedOutput(
                "videoops-test-bucket",
                "outputs/" + job.id() + "/" + claimed.claimToken() + "/vertical.mp4",
                2048L,
                "\"output-etag\""
            );

        assertTrue(
            completionService.complete(
                job.id(),
                eventId,
                claimed.claimToken(),
                output
            )
        );

        // Once completed, ownership is cleared.
        boolean renewed = leaseService.renew(
            job.id(),
            claimed.claimToken()
        );

        assertFalse(renewed);

        assertEquals(
            JobStatus.COMPLETED,
            jobRepository.findById(job.id())
                .orElseThrow()
                .getStatus()
        );

        assertNull(getWorkerLeaseUntil(job.id()));
    }



    @Test
    void shouldRejectSharedOutputKeyForNewClaim() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        S3UploadedOutput oldFormat = new S3UploadedOutput(
            "videoops-test-bucket",
            "outputs/" + job.id() + "/vertical.mp4",
            2048L,
            "\"etag\""
        );

        assertFalse(completionService.complete(
            job.id(), eventId, claimed.claimToken(), oldFormat
        ));

        assertEquals(
            JobStatus.PROCESSING,
            jobRepository.findById(job.id()).orElseThrow().getStatus()
        );
    }

    @Test
    void shouldAcknowledgeCompletedAttemptSpecificOutput() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());

        WorkerJobInput claimed = claimService.claim(job.id(), eventId)
            .orElseThrow();

        S3UploadedOutput output = validOutput(
            job.id(), claimed.claimToken()
        );

        assertTrue(completionService.complete(
            job.id(), eventId, claimed.claimToken(), output
        ));

        SqsClient sqsClient = mock(SqsClient.class);
        WorkerSqsAcknowledgementService acknowledgements =
            new WorkerSqsAcknowledgementService(
                sqsClient,
                jdbcTemplate,
                "https://sqs.ap-south-1.amazonaws.com/" +
                    "123456789012/videoops-render-dev"
            );

        ReceivedRenderJob received = new ReceivedRenderJob(
            "message-123",
            "receipt-123",
            new RenderJobMessage(
                1,
                "RENDER_REQUESTED",
                eventId,
                job.id()
            )
        );

        assertTrue(acknowledgements.acknowledgeIfCompleted(received));

        verify(sqsClient).deleteMessage(any(DeleteMessageRequest.class));
    }



@Test
void shouldReclaimExpiredProcessingJob() {

    VideoJob job = createCloudJob();
    UUID eventId = markEventSent(job.id());

    // Worker A starts processing
    WorkerJobInput first =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    assertNotNull(first.claimToken());

    // Simulate Worker A crashing and its lease expiring
    expireWorkerLease(job.id());

    // Worker B reclaims the same job
    WorkerJobInput second =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    assertEquals(first.jobId(), second.jobId());

    // Each processing attempt must own a different token
    assertNotEquals(
        first.claimToken(),
        second.claimToken()
    );

    var saved = jdbcTemplate.queryForMap(
        """
        SELECT status,
               worker_claim_token,
               worker_attempt_count,
               worker_lease_until
        FROM render_jobs
        WHERE id = ?
        """,
        job.id()
    );

    assertEquals("PROCESSING", saved.get("status"));

    assertEquals(
        second.claimToken(),
        saved.get("worker_claim_token")
    );

    assertEquals(
        2,
        ((Number) saved.get("worker_attempt_count"))
            .intValue()
    );

    assertNotNull(saved.get("worker_lease_until"));
}



@Test
void shouldNotReclaimJobWithActiveLease() {

    VideoJob job = createCloudJob();
    UUID eventId = markEventSent(job.id());

    WorkerJobInput first =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    // Lease is still valid.
    assertTrue(
        claimService.claim(job.id(), eventId)
            .isEmpty()
    );

    var saved = jdbcTemplate.queryForMap(
        """
        SELECT worker_claim_token,
               worker_attempt_count
        FROM render_jobs
        WHERE id = ?
        """,
        job.id()
    );

    assertEquals(
        first.claimToken(),
        saved.get("worker_claim_token")
    );

    assertEquals(
        1,
        ((Number) saved.get("worker_attempt_count"))
            .intValue()
    );
}



@Test
void shouldRejectOldWorkerCompletionAfterReclaim() {

    VideoJob job = createCloudJob();
    UUID eventId = markEventSent(job.id());

    WorkerJobInput first =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    expireWorkerLease(job.id());

    WorkerJobInput second =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    // Worker A attempts to complete its old processing attempt
    assertFalse(
        completionService.complete(
            job.id(),
            eventId,
            first.claimToken(),
            validOutput(job.id(), first.claimToken())
        )
    );

    assertEquals(
        JobStatus.PROCESSING,
        jobRepository.findById(job.id())
            .orElseThrow()
            .getStatus()
    );

    // Worker B still owns the job and can complete it
    assertTrue(
        completionService.complete(
            job.id(),
            eventId,
            second.claimToken(),
            validOutput(job.id(), second.claimToken())
        )
    );

    assertEquals(
        JobStatus.COMPLETED,
        jobRepository.findById(job.id())
            .orElseThrow()
            .getStatus()
    );
}



@Test
void shouldRejectOldHeartbeatAfterReclaim() {

    VideoJob job = createCloudJob();
    UUID eventId = markEventSent(job.id());

    WorkerJobInput first =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    expireWorkerLease(job.id());

    WorkerJobInput second =
        claimService.claim(job.id(), eventId)
            .orElseThrow();

    // Old worker cannot renew ownership
    assertFalse(
        leaseService.renew(
            job.id(),
            first.claimToken()
        )
    );

    // Current worker can renew successfully
    assertTrue(
        leaseService.renew(
            job.id(),
            second.claimToken()
        )
    );
}

    // ---- A3: messages for FAILED jobs are acknowledged instead of redelivered ----
    private WorkerSqsAcknowledgementService acknowledgements(SqsClient sqs) {
        return new WorkerSqsAcknowledgementService(sqs, jdbcTemplate,
            "https://sqs.ap-south-1.amazonaws.com/123456789012/videoops-render-dev");
    }

    private ReceivedRenderJob received(UUID jobId, UUID eventId) {
        return new ReceivedRenderJob("message-123", "receipt-123",
            new RenderJobMessage(1, "RENDER_REQUESTED", eventId, jobId));
    }

    @Test
    void shouldAcknowledgeMessageOfPermanentlyFailedJob() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId).orElseThrow();
        assertTrue(claimService.recordFailure(job.id(), claimed.claimToken(),
            videoops_api.job.FailureCode.UNREADABLE_VIDEO, "Processing error"));

        SqsClient sqs = mock(SqsClient.class);
        assertTrue(acknowledgements(sqs).acknowledgeIfFailed(received(job.id(), eventId)));
        verify(sqs).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void shouldNotAcknowledgeJobThatWillBeRetried() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId).orElseThrow();
        assertTrue(claimService.recordFailure(job.id(), claimed.claimToken(),
            videoops_api.job.FailureCode.PROCESSING_ERROR, "Processing error"));

        SqsClient sqs = mock(SqsClient.class);
        assertFalse(acknowledgements(sqs).acknowledgeIfFailed(received(job.id(), eventId)));
        verify(sqs, org.mockito.Mockito.never()).deleteMessage(any(DeleteMessageRequest.class));
    }

    @Test
    void shouldNotAcknowledgeFailedJobForAnotherEvent() {
        VideoJob job = createCloudJob();
        UUID eventId = markEventSent(job.id());
        WorkerJobInput claimed = claimService.claim(job.id(), eventId).orElseThrow();
        assertTrue(claimService.recordFailure(job.id(), claimed.claimToken(),
            videoops_api.job.FailureCode.VIDEO_TOO_LONG, "Processing error"));

        SqsClient sqs = mock(SqsClient.class);
        assertFalse(acknowledgements(sqs).acknowledgeIfFailed(received(job.id(), UUID.randomUUID())));
        verify(sqs, org.mockito.Mockito.never()).deleteMessage(any(DeleteMessageRequest.class));
    }
}