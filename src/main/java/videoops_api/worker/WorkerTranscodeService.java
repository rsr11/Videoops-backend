
package videoops_api.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import videoops_api.job.FailureCode;
import videoops_api.video.VideoConversionService;
import videoops_api.video.VideoProbeService;
import videoops_api.video.VideoProcessingException;
import videoops_api.video.VideoValidationService;
import videoops_api.video.VideoPreset;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerTranscodeService {

    private final S3VideoDownloadService downloader;
    private final VideoConversionService converter;
    private final VideoValidationService validator;
    private final VideoProbeService probe;
    private final int maxVideoSeconds;

    // Rounding in container metadata can report a 2:00 video as 120.02 s; allow half a second.
    static final double DURATION_TOLERANCE_SECONDS = 0.5;

    public WorkerTranscodeService(
            S3VideoDownloadService downloader,
            VideoConversionService converter,
            VideoValidationService validator,
            VideoProbeService probe,
            @Value("${videoops.processing.max-video-seconds:120}") int maxVideoSeconds
    ) {
        if (maxVideoSeconds < 1 || maxVideoSeconds > 3600) {
            throw new IllegalArgumentException("videoops.processing.max-video-seconds must be 1-3600");
        }
        this.downloader = downloader;
        this.converter = converter;
        this.validator = validator;
        this.probe = probe;
        this.maxVideoSeconds = maxVideoSeconds;
    }

    public Path transcode(
            UUID jobId,
            String objectKey,
            VideoPreset preset,
            Path workDirectory
    ) throws IOException, InterruptedException {

        Objects.requireNonNull(jobId);
        Objects.requireNonNull(preset);
        Objects.requireNonNull(workDirectory);

        Path directory =
            workDirectory.toAbsolutePath().normalize();

        Files.createDirectories(directory);

        Path input = directory.resolve("original.mp4");
        Path output = directory.resolve("rendered.mp4");

        // Avoid overwriting another operation's files.
        if (Files.exists(input) || Files.exists(output)) {
            throw new FileAlreadyExistsException(
                "Worker directory already contains video files"
            );
        }

        try {

            // 1. Download original from S3
            try (WorkerStageTimer timer =
                     new WorkerStageTimer(jobId, "s3_source_download")) {

                downloader.download(objectKey, input);
                timer.success();
            }

            // 2. Check the source on the server before spending time converting it.
            //    Unreadable files and videos over the limit fail now and are not retried.
            try (WorkerStageTimer timer =
                     new WorkerStageTimer(jobId, "ffprobe_source_check")) {

                double seconds = probe.durationSeconds(input);
                if (seconds > maxVideoSeconds + DURATION_TOLERANCE_SECONDS) {
                    throw new VideoProcessingException(FailureCode.VIDEO_TOO_LONG,
                        "Source is " + seconds + " s; limit is " + maxVideoSeconds + " s");
                }
                timer.success();
            }

            // 3. Convert using existing FFmpeg engine
            try (WorkerStageTimer timer =
                     new WorkerStageTimer(jobId, "ffmpeg_conversion")) {

                converter.convert(input, output, preset);
                timer.success();
            }

            // 4. Validate using existing FFprobe service
            try (WorkerStageTimer timer =
                     new WorkerStageTimer(jobId, "ffprobe_validation")) {

                validator.validate(output, preset);
                timer.success();
            }

            // 5. Original is no longer needed
            Files.deleteIfExists(input);

            // 6. Return output for later S3 upload
            return output;

        } catch (IOException |
                 InterruptedException |
                 RuntimeException e) {

            cleanup(input, e);
            cleanup(output, e);

            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }

            throw e;
        }
    }

    private void cleanup(Path file, Exception cause) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException cleanupError) {
            cause.addSuppressed(cleanupError);
        }
    }
}