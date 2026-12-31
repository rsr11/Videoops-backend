package videoops_api.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import videoops_api.job.FailureCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerJobProcessor {
    private static final Logger log = LoggerFactory.getLogger(WorkerJobProcessor.class);

    private final WorkerSqsAcknowledgementService acknowledgements;
    private final WorkerJobClaimService claims;
    private final WorkerTranscodeService transcoder;
    private final S3OutputUploadService uploader;
    private final WorkerLeaseHeartbeat heartbeats;
    private final WorkerJobCompletionService completion;
    private final String expectedBucket;
    private final Path workRoot;

    // Preserve the constructor order used by your 98/102-test suite.
    public WorkerJobProcessor(
            WorkerSqsAcknowledgementService acknowledgements,
            WorkerJobClaimService claims,
            WorkerTranscodeService transcoder,
            S3OutputUploadService uploader,
            WorkerLeaseHeartbeat heartbeats,
            WorkerJobCompletionService completion,
            @Value("${AWS_S3_BUCKET}") String expectedBucket,
            @Value("${videoops.worker.work-directory:${java.io.tmpdir}/videoops-worker}")
            String workDirectory) {
        this.acknowledgements = Objects.requireNonNull(acknowledgements);
        this.claims = Objects.requireNonNull(claims);
        this.transcoder = Objects.requireNonNull(transcoder);
        this.uploader = Objects.requireNonNull(uploader);
        this.heartbeats = Objects.requireNonNull(heartbeats);
        this.completion = Objects.requireNonNull(completion);
        if (expectedBucket == null || expectedBucket.isBlank()) {
            throw new IllegalArgumentException("Worker S3 bucket is required");
        }
        this.expectedBucket = expectedBucket;
        this.workRoot = Path.of(workDirectory).toAbsolutePath().normalize();
    }

    public boolean process(ReceivedRenderJob received) throws IOException, InterruptedException {
        Objects.requireNonNull(received);
        Objects.requireNonNull(received.payload());
        UUID jobId = Objects.requireNonNull(received.payload().jobId());
        UUID eventId = Objects.requireNonNull(received.payload().eventId());

        if (acknowledgements.acknowledgeIfCompleted(received)) {
            log.info("Already completed job {}; duplicate acknowledged", jobId);
            return true;
        }
        if (acknowledgements.acknowledgeIfFailed(received)) {
            log.info("Job {} already failed; message acknowledged", jobId);
            return true;
        }

        var maybeJob = claims.claim(jobId, eventId);
        if (maybeJob.isEmpty()) {
            // In flight with another worker, scheduled for retry, or failed.
            return false;
        }
        WorkerJobInput job = maybeJob.get();
        boolean committed = false;
        // Fallback reason if the failure carries no code of its own (see FailureCode.classify).
        FailureCode stageFailure = FailureCode.UNKNOWN;
        try (WorkerStageTimer total = new WorkerStageTimer(jobId, "claimed_job_total")) {
            if (!expectedBucket.equals(job.sourceBucket())) {
                throw new IllegalStateException("Untrusted source bucket for job " + jobId);
            }

            try (WorkerLeaseHeartbeat.LeaseHandle lease =
                     heartbeats.start(jobId, job.claimToken())) {
                Files.createDirectories(workRoot);
                Path directory = Files.createTempDirectory(workRoot, "job-" + jobId + "-");
                try {
                    Path output;
                    stageFailure = FailureCode.PROCESSING_ERROR;
                    try (WorkerStageTimer timer = new WorkerStageTimer(jobId, "download_convert_validate")) {
                        output = transcoder.transcode(
                            jobId, job.sourceKey(), job.preset(), job.cropPosition(), directory);
                        timer.success();
                    }
                    lease.assertOwned();
                    S3UploadedOutput uploaded;
                    stageFailure = FailureCode.PROCESSING_ERROR;
                    try (WorkerStageTimer timer = new WorkerStageTimer(jobId, "s3_output_upload")) {
                        uploaded = uploader.upload(jobId, job.claimToken(), job.preset(), output);
                        timer.success();
                    }
                    lease.assertOwned();

                    stageFailure = FailureCode.PROCESSING_ERROR;
                    try (WorkerStageTimer timer = new WorkerStageTimer(jobId, "database_completion")) {
                        if (!completion.complete(jobId, eventId, job.claimToken(), uploaded)) {
                            throw new IllegalStateException("Completion rejected for job " + jobId);
                        }
                        committed = true;
                        timer.success();
                    }

                    // A failed SQS acknowledgement may be retried on redelivery;
                    // do NOT revert a committed COMPLETED job.
                    try (WorkerStageTimer timer = new WorkerStageTimer(jobId, "sqs_acknowledgement")) {
                        if (!acknowledgements.acknowledgeIfCompleted(received)) {
                            throw new IllegalStateException("Acknowledgement not confirmed for " + jobId);
                        }
                        timer.success();
                    }
                    total.success();
                    return true;
                } finally {
                    cleanup(directory);
                }
            }
        } catch (IOException | InterruptedException | RuntimeException error) {
            if (!committed) {
                try {
                    FailureCode code = FailureCode.classify(error, stageFailure);
                    boolean recorded = claims.recordFailure(
                        jobId, job.claimToken(), code,
                        "Processing error: " + code + " (" + error.getClass().getSimpleName() + ")");
                    if (!recorded) {
                        log.warn("Failure for job {} could not change claim (stale/expired lease)", jobId);
                    }
                } catch (RuntimeException stateError) {
                    error.addSuppressed(stateError);
                }
            }
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw error;
        }
    }

    private void cleanup(Path directory) {
        for (String name : List.of("original.mp4", "rendered.mp4")) {
            try {
                Files.deleteIfExists(directory.resolve(name));
            } catch (IOException e) {
                log.warn("Could not delete temporary {} for {}", name, directory, e);
            }
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException e) {
            log.warn("Could not remove temporary directory {}", directory, e);
        }
    }
}