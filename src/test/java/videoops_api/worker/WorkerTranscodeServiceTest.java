package videoops_api.worker;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import videoops_api.video.VideoConversionService;
import videoops_api.video.VideoValidationService;
import videoops_api.video.VideoProbeService;
import videoops_api.video.VideoProcessingException;
import videoops_api.job.FailureCode;
import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkerTranscodeServiceTest {

    private static final String KEY =
        "uploads/08f140e6-2bb8-4521-b9b4-e7b99abe5c16.mp4";

    // Not the default (50), so a lost position would fail these tests.
    private static final int CROP = 20;

    @TempDir
    Path tempDir;

    private S3VideoDownloadService downloader;
    private VideoConversionService converter;
    private VideoValidationService validator;
    private VideoProbeService probe;
    private videoops_api.plan.JobPlanLookup plans;

    private WorkerTranscodeService service;
    private UUID jobId;
    private Logger stageLogger;
    private Level originalLevel;
    private ListAppender<ILoggingEvent> stageLogs;

    @BeforeEach
    void setUp() throws Exception {
        jobId = UUID.randomUUID();
        stageLogger = (Logger) LoggerFactory.getLogger(WorkerStageTimer.class);
        originalLevel = stageLogger.getLevel();
        stageLogger.setLevel(Level.INFO);
        stageLogs = new ListAppender<>();
        stageLogs.start();
        stageLogger.addAppender(stageLogs);

        downloader = mock(S3VideoDownloadService.class);
        converter = mock(VideoConversionService.class);
        validator = mock(VideoValidationService.class);
        probe = mock(VideoProbeService.class);
        when(probe.durationSeconds(any(Path.class))).thenReturn(10.0);
        plans = mock(videoops_api.plan.JobPlanLookup.class);
        when(plans.limitsForJob(any())).thenReturn(limits(120));

        service = new WorkerTranscodeService(
            downloader,
            converter,
            validator,
            probe,
            plans
        );
    }

    @AfterEach
    void tearDown() {
        if (stageLogger != null && stageLogs != null) {
            stageLogger.detachAppender(stageLogs);
            stageLogger.setLevel(originalLevel);
            stageLogs.stop();
        }
    }

    // Verify the exact job, stage order, outcome and non-negative duration.
    // No sleep or fixed timing threshold: fast mocked calls can take 0 ms.
    private void assertStages(String... expected) {
        var messages = stageLogs.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .toList();
        assertEquals(expected.length, messages.size(), messages.toString());
        for (int i = 0; i < expected.length; i++) {
            String prefix = "worker_stage job_id=" + jobId + " stage="
                + expected[i] + " duration_ms=";
            String message = messages.get(i);
            assertTrue(message.startsWith(prefix), message);
            String duration = message.substring(prefix.length());
            assertTrue(duration.matches("[0-9]+"), message);
            assertTrue(Long.parseLong(duration) >= 0, message);
        }
    }

    private void mockDownload() throws Exception {

        when(downloader.download(
            eq(KEY),
            any(Path.class)
        )).thenAnswer(invocation -> {

            Path input = invocation.getArgument(1);

            Files.writeString(input, "original-video");
            return input;
        });
    }

    @Test
    void shouldDownloadConvertAndValidate()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(
                output,
                "converted-video"
            );

            return null;

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.VERTICAL),
            eq(CROP)
        );

        Path directory = tempDir.resolve("job-1");

        Path result = service.transcode(
            jobId,
            KEY,
            VideoPreset.VERTICAL,
            CROP,
            directory
        );

        Path expectedOutput =
            directory.resolve("rendered.mp4");

        assertEquals(expectedOutput, result);
        assertTrue(Files.exists(result));

        // Original should be removed after conversion
        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        verify(validator).validate(
            expectedOutput,
            VideoPreset.VERTICAL
        );

        // Verify correct execution order
        var order = inOrder(
            downloader,
            converter,
            validator
        );

        order.verify(downloader).download(
            eq(KEY),
            any(Path.class)
        );

        order.verify(converter).convert(
            any(Path.class),
            eq(expectedOutput),
            eq(VideoPreset.VERTICAL),
            eq(CROP)
        );

        order.verify(validator).validate(
            expectedOutput,
            VideoPreset.VERTICAL
        );
        assertStages(
            "s3_source_download outcome=success",
            "ffprobe_source_check outcome=success",
            "ffmpeg_conversion outcome=success",
            "ffprobe_validation outcome=success"
        );
    }

    @Test
    void shouldCleanFilesWhenConversionFails()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(output, "partial");

            throw new IOException("FFmpeg failed");

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.VERTICAL),
            eq(CROP)
        );

        Path directory = tempDir.resolve("job-2");

        assertThrows(
            IOException.class,
            () -> service.transcode(
                jobId,
                KEY,
                VideoPreset.VERTICAL,
                CROP,
                directory
            )
        );

        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        assertFalse(Files.exists(
            directory.resolve("rendered.mp4")
        ));

        verifyNoInteractions(validator);
        assertStages(
            "s3_source_download outcome=success",
            "ffprobe_source_check outcome=success",
            "ffmpeg_conversion outcome=not_completed"
        );
    }

    @Test
    void shouldCleanFilesWhenValidationFails()
            throws Exception {

        mockDownload();

        doAnswer(invocation -> {

            Path output = invocation.getArgument(1);

            Files.writeString(output, "invalid-output");
            return null;

        }).when(converter).convert(
            any(Path.class),
            any(Path.class),
            eq(VideoPreset.SQUARE),
            eq(CROP)
        );

        doThrow(new IOException("Invalid video"))
            .when(validator)
            .validate(
                any(Path.class),
                eq(VideoPreset.SQUARE)
            );

        Path directory = tempDir.resolve("job-3");

        assertThrows(
            IOException.class,
            () -> service.transcode(
                jobId,
                KEY,
                VideoPreset.SQUARE,
                CROP,
                directory
            )
        );

        assertFalse(Files.exists(
            directory.resolve("original.mp4")
        ));

        assertFalse(Files.exists(
            directory.resolve("rendered.mp4")
        ));
        assertStages(
            "s3_source_download outcome=success",
            "ffprobe_source_check outcome=success",
            "ffmpeg_conversion outcome=success",
            "ffprobe_validation outcome=not_completed"
        );
    }

    @Test
    void shouldLogFailedDownloadAndSkipLaterStages() throws Exception {
        when(downloader.download(eq(KEY), any(Path.class)))
            .thenAnswer(invocation -> {
                Path input = invocation.getArgument(1);
                Files.writeString(input, "partial-download");
                throw new IOException("S3 download failed");
            });
        Path directory = tempDir.resolve("job-download-failure");

        assertThrows(IOException.class,
            () -> service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, directory));

        assertFalse(Files.exists(directory.resolve("original.mp4")));
        assertFalse(Files.exists(directory.resolve("rendered.mp4")));
        verifyNoInteractions(converter, validator);
        assertStages("s3_source_download outcome=not_completed");
    }

    @Test
    void shouldLogInterruptedConversionAndPreserveInterrupt() throws Exception {
        mockDownload();
        doAnswer(invocation -> {
            Path output = invocation.getArgument(1);
            Files.writeString(output, "partial-output");
            throw new InterruptedException("FFmpeg interrupted");
        }).when(converter).convert(
            any(Path.class), any(Path.class), eq(VideoPreset.VERTICAL), eq(CROP));
        Path directory = tempDir.resolve("job-interrupted");

        try {
            assertThrows(InterruptedException.class,
                () -> service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, directory));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // Avoid leaking the interrupted flag to the JUnit runner.
            Thread.interrupted();
        }

        assertFalse(Files.exists(directory.resolve("original.mp4")));
        assertFalse(Files.exists(directory.resolve("rendered.mp4")));
        verifyNoInteractions(validator);
        assertStages(
            "s3_source_download outcome=success",
            "ffprobe_source_check outcome=success",
            "ffmpeg_conversion outcome=not_completed"
        );
    }

    // ---- A3: source length check before converting ----
    @Test
    void tooLongVideoFailsBeforeConversion() throws Exception {
        mockDownload();
        when(probe.durationSeconds(any(Path.class))).thenReturn(121.0);
        Path directory = tempDir.resolve("job");
        var error = assertThrows(VideoProcessingException.class,
            () -> service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, directory));
        assertEquals(FailureCode.VIDEO_TOO_LONG, error.code());
        verifyNoInteractions(converter, validator);
        assertFalse(Files.exists(directory.resolve("original.mp4")));
        assertStages("s3_source_download outcome=success", "ffprobe_source_check outcome=not_completed");
    }

    @Test
    void videoAtTheLimitIsAccepted() throws Exception {
        mockDownload();
        when(probe.durationSeconds(any(Path.class))).thenReturn(120.4);
        service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, tempDir.resolve("job"));
        verify(converter).convert(any(Path.class), any(Path.class), eq(VideoPreset.VERTICAL), eq(CROP));
    }

    @Test
    void unreadableSourceFailsBeforeConversion() throws Exception {
        mockDownload();
        when(probe.durationSeconds(any(Path.class)))
            .thenThrow(new VideoProcessingException(FailureCode.UNREADABLE_VIDEO, "Source has no video stream"));
        var error = assertThrows(VideoProcessingException.class,
            () -> service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, tempDir.resolve("job")));
        assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
        verifyNoInteractions(converter, validator);
    }

    private static videoops_api.plan.PlanLimits limits(int maxVideoSeconds) {
        return new videoops_api.plan.PlanLimits(30, 5, 1, maxVideoSeconds, 104857600L, 7);
    }

    @Test
    void lengthLimitComesFromTheJobOwnersPlan() throws Exception {
        mockDownload();
        when(probe.durationSeconds(any(Path.class))).thenReturn(200.0);
        when(plans.limitsForJob(jobId)).thenReturn(limits(300));
        service.transcode(jobId, KEY, VideoPreset.VERTICAL, CROP, tempDir.resolve("job"));
        verify(converter).convert(any(Path.class), any(Path.class), eq(VideoPreset.VERTICAL), eq(CROP));
    }
}