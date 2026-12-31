package videoops_api.worker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerJobProcessorTest {

    // Not the default (50), so a lost position would fail these tests.
    private static final int CROP = 20;

    private static final String BUCKET = "videoops-test-bucket";
    private static final String KEY =
        "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";

    @TempDir
    Path tempDir;

    private WorkerSqsAcknowledgementService acknowledgements;
    private WorkerJobClaimService claims;
    private WorkerTranscodeService transcoder;
    private S3OutputUploadService uploader;
    private WorkerJobCompletionService completion;
    private WorkerLeaseHeartbeat heartbeats;
    private WorkerLeaseHeartbeat.LeaseHandle leaseHandle;

    private WorkerJobProcessor processor;

    private UUID jobId;
    private UUID eventId;
    private ReceivedRenderJob received;
    private WorkerJobInput job;
    private S3UploadedOutput uploaded;

    @BeforeEach
    void setUp() {
        acknowledgements = mock(WorkerSqsAcknowledgementService.class);
        claims = mock(WorkerJobClaimService.class);
        transcoder = mock(WorkerTranscodeService.class);
        uploader = mock(S3OutputUploadService.class);
        completion = mock(WorkerJobCompletionService.class);
        heartbeats = mock(WorkerLeaseHeartbeat.class);
        leaseHandle = mock(WorkerLeaseHeartbeat.LeaseHandle.class);

        // Matches the constructor argument order in your supplied test file.
        // If your production constructor expects completion before heartbeats,
        // swap these two arguments to match its actual signature.
        processor = new WorkerJobProcessor(
            acknowledgements,
            claims,
            transcoder,
            uploader,
            heartbeats,
            completion,
            BUCKET,
            tempDir.toString()
        );

        jobId = UUID.randomUUID();
        eventId = UUID.randomUUID();

        received = new ReceivedRenderJob(
            "sqs-msg-123",
            "receipt-123",
            new RenderJobMessage(
                1,
                "RENDER_REQUESTED",
                eventId,
                jobId
            )
        );

        job = new WorkerJobInput(
            jobId,
            VideoPreset.VERTICAL,
            BUCKET,
            KEY,
            UUID.randomUUID(),
            CROP
        );

        uploaded = new S3UploadedOutput(
            BUCKET,
            "outputs/" + jobId + "/" + job.claimToken() + "/vertical.mp4",
            2048L,
            "\"output-etag\""
        );

        // Without this stub, heartbeat.start() returns null in Mockito.
        when(heartbeats.start(jobId, job.claimToken()))
            .thenReturn(leaseHandle);
    }

    private void mockSuccessfulProcessing() throws Exception {
        when(claims.claim(jobId, eventId))
            .thenReturn(Optional.of(job));

        when(transcoder.transcode(
            eq(jobId),
            eq(KEY),
            eq(VideoPreset.VERTICAL),
            eq(CROP),
            any(Path.class)
        )).thenAnswer(invocation -> {
            Path directory = invocation.getArgument(4);
            Path output = directory.resolve("rendered.mp4");
            Files.writeString(output, "converted-video");
            return output;
        });

        when(uploader.upload(
            eq(jobId),
            eq(job.claimToken()),
            eq(VideoPreset.VERTICAL),
            any(Path.class)
        )).thenReturn(uploaded);
    }

    private void assertNoTemporaryFiles() throws IOException {
        try (Stream<Path> entries = Files.list(tempDir)) {
            assertEquals(0L, entries.count());
        }
    }

    @Test
    void shouldProcessAndAcknowledgeCompletedJob() throws Exception {
        mockSuccessfulProcessing();

        when(acknowledgements.acknowledgeIfCompleted(received))
            .thenReturn(false, true);
        when(completion.complete(
            jobId,
            eventId,
            job.claimToken(),
            uploaded
        )).thenReturn(true);

        assertTrue(processor.process(received));

        var order = inOrder(
            acknowledgements,
            claims,
            heartbeats,
            leaseHandle,
            transcoder,
            uploader,
            completion
        );

        order.verify(acknowledgements)
            .acknowledgeIfCompleted(received);
        order.verify(claims).claim(jobId, eventId);
        order.verify(heartbeats).start(jobId, job.claimToken());
        order.verify(transcoder).transcode(
            eq(jobId),
            eq(KEY),
            eq(VideoPreset.VERTICAL),
            eq(CROP),
            any(Path.class)
        );
        order.verify(leaseHandle).assertOwned();
        order.verify(uploader).upload(
            eq(jobId),
            eq(job.claimToken()),
            eq(VideoPreset.VERTICAL),
            any(Path.class)
        );
        order.verify(leaseHandle).assertOwned();
        order.verify(completion).complete(
            jobId, eventId, job.claimToken(), uploaded
        );
        order.verify(acknowledgements)
            .acknowledgeIfCompleted(received);
        order.verify(leaseHandle).close();

        assertNoTemporaryFiles();
    }

    @Test
    void shouldAcknowledgeAlreadyCompletedJob() throws Exception {
        when(acknowledgements.acknowledgeIfCompleted(received))
            .thenReturn(true);

        assertTrue(processor.process(received));
        verifyNoInteractions(claims, transcoder, uploader, completion, heartbeats);
        assertNoTemporaryFiles();
    }

    @Test
    void shouldNotProcessJobThatCannotBeClaimed() throws Exception {
        when(claims.claim(jobId, eventId))
            .thenReturn(Optional.empty());

        assertFalse(processor.process(received));
        verifyNoInteractions(transcoder, uploader, completion, heartbeats);
        verify(acknowledgements, times(1))
            .acknowledgeIfCompleted(received);
        assertNoTemporaryFiles();
    }

    @Test
    void shouldNotUploadWhenTranscodingFails() throws Exception {
        when(claims.claim(jobId, eventId))
            .thenReturn(Optional.of(job));

        when(transcoder.transcode(
            eq(jobId),
            eq(KEY),
            eq(VideoPreset.VERTICAL),
            eq(CROP),
            any(Path.class)
        )).thenAnswer(invocation -> {
            Path directory = invocation.getArgument(4);
            Files.writeString(directory.resolve("original.mp4"), "partial-input");
            Files.writeString(directory.resolve("rendered.mp4"), "partial-output");
            throw new IOException("FFmpeg failed");
        });

        assertThrows(IOException.class, () -> processor.process(received));

        verifyNoInteractions(uploader, completion);
        verify(acknowledgements, times(1))
            .acknowledgeIfCompleted(received);
        verify(leaseHandle).close();
        assertNoTemporaryFiles();
    }

    @Test
    void shouldNotAcknowledgeWhenDatabaseCompletionFails() throws Exception {
        mockSuccessfulProcessing();

        when(completion.complete(
            jobId, eventId, job.claimToken(), uploaded
        )).thenReturn(false);

        assertThrows(IllegalStateException.class,
            () -> processor.process(received));

        verify(acknowledgements, times(1))
            .acknowledgeIfCompleted(received);
        verify(leaseHandle).close();
        assertNoTemporaryFiles();
    }

    @Test
    void shouldReportUnconfirmedAcknowledgement() throws Exception {
        mockSuccessfulProcessing();

        when(completion.complete(
            jobId, eventId, job.claimToken(), uploaded
        )).thenReturn(true);
        when(acknowledgements.acknowledgeIfCompleted(received))
            .thenReturn(false);

        assertThrows(IllegalStateException.class,
            () -> processor.process(received));

        verify(acknowledgements, times(2))
            .acknowledgeIfCompleted(received);
        verify(leaseHandle).close();
        assertNoTemporaryFiles();
    }

    @Test
    void shouldNotUploadAfterWorkerLosesLease() throws Exception {
        mockSuccessfulProcessing();

        // The lease fails at the boundary after conversion, before S3 upload.
        doThrow(new IllegalStateException("Lease lost"))
            .when(leaseHandle).assertOwned();

        assertThrows(IllegalStateException.class,
            () -> processor.process(received));

        verifyNoInteractions(uploader, completion);
        verify(leaseHandle).close();
        assertNoTemporaryFiles();
    }

    // ---- Failure codes (feature 2) ----
    private void failTranscodeWith(Exception error) throws Exception {
        when(claims.claim(jobId, eventId)).thenReturn(Optional.of(job));
        when(transcoder.transcode(eq(jobId), eq(KEY), eq(VideoPreset.VERTICAL), eq(CROP), any(Path.class)))
            .thenThrow(error);
    }

    @Test
    void recordsCodeCarriedByTypedVideoFailure() throws Exception {
        failTranscodeWith(new videoops_api.video.VideoProcessingException(
            videoops_api.job.FailureCode.UNREADABLE_VIDEO, "FFmpeg failed: moov atom not found"));
        assertThrows(IOException.class, () -> processor.process(received));
        verify(claims).recordFailure(eq(jobId), eq(job.claimToken()),
            eq(videoops_api.job.FailureCode.UNREADABLE_VIDEO), anyString());
    }

    @Test
    void untypedTranscodeFailureRecordsProcessingError() throws Exception {
        failTranscodeWith(new IOException("disk full"));
        assertThrows(IOException.class, () -> processor.process(received));
        verify(claims).recordFailure(eq(jobId), eq(job.claimToken()),
            eq(videoops_api.job.FailureCode.PROCESSING_ERROR), anyString());
    }

    @Test
    void uploadFailureRecordsProcessingError() throws Exception {
        mockSuccessfulProcessing();
        when(uploader.upload(eq(jobId), eq(job.claimToken()), eq(VideoPreset.VERTICAL), any(Path.class)))
            .thenThrow(new IOException("S3 PutObject failed"));
        assertThrows(IOException.class, () -> processor.process(received));
        verify(claims).recordFailure(eq(jobId), eq(job.claimToken()),
            eq(videoops_api.job.FailureCode.PROCESSING_ERROR), anyString());
    }

    @Test
    void rejectedCompletionRecordsProcessingError() throws Exception {
        mockSuccessfulProcessing();
        when(completion.complete(jobId, eventId, job.claimToken(), uploaded)).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> processor.process(received));
        verify(claims).recordFailure(eq(jobId), eq(job.claimToken()),
            eq(videoops_api.job.FailureCode.PROCESSING_ERROR), anyString());
    }

    @Test
    void recordedReasonContainsNoRawExceptionMessage() throws Exception {
        failTranscodeWith(new IOException("FFmpeg failed: /tmp/videoops/job-secret/original.mp4"));
        assertThrows(IOException.class, () -> processor.process(received));
        verify(claims).recordFailure(eq(jobId), eq(job.claimToken()), any(),
            argThat(reason -> !reason.contains("/tmp") && !reason.contains("FFmpeg failed")));
    }

    @Test
    void alreadyFailedJobMessageIsAcknowledgedWithoutClaiming() throws Exception {
        when(acknowledgements.acknowledgeIfFailed(received)).thenReturn(true);
        assertTrue(processor.process(received));
        verify(claims, never()).claim(any(), any());
        verifyNoInteractions(transcoder, uploader);
    }
}