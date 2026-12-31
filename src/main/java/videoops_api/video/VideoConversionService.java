package videoops_api.video;

import org.springframework.stereotype.Service;
import videoops_api.job.FailureCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
public class VideoConversionService {

    /** Keeps the centre of the frame. */
    public void convert(
            Path input,
            Path output,
            VideoPreset preset
    ) throws IOException, InterruptedException {
        convert(input, output, preset, CropPosition.CENTER);
    }

    /** cropPosition: 0 = left/top, 50 = centre, 100 = right/bottom (see CropPosition). */
    public void convert(
            Path input,
            Path output,
            VideoPreset preset,
            int cropPosition
    ) throws IOException, InterruptedException {

        CropPosition.require(cropPosition);

        int width = preset.getWidth();
        int height = preset.getHeight();

        String filter = String.format(
            "scale=%d:%d:force_original_aspect_ratio=increase," +
            "crop=%d:%d:(in_w-out_w)*%d/100:(in_h-out_h)*%d/100,setsar=1",
            width, height, width, height, cropPosition, cropPosition
        );

        Path logFile = Files.createTempFile(
            "videoops-ffmpeg-", ".log"
        );

        Process process = null;

        try {
            // The source is read only as a local MP4/MOV file (see VideoProbeService.SOURCE_INPUT_OPTIONS).
            List<String> command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-y"));
            command.addAll(VideoProbeService.SOURCE_INPUT_OPTIONS);
            command.addAll(List.of(
                "-i", input.toString(),
                "-map", "0:v:0",
                "-map", "0:a:0?",
                "-vf", filter,
                "-c:v", "libx264",
                "-preset", "veryfast",
                "-crf", "23",
                "-pix_fmt", "yuv420p",
                "-c:a", "aac",
                "-movflags", "+faststart",
                output.toString()
            ));
            ProcessBuilder builder = new ProcessBuilder(command);

            builder.redirectError(logFile.toFile());
            builder.redirectOutput(
                ProcessBuilder.Redirect.DISCARD
            );

            process = builder.start();

            boolean completed = process.waitFor(
                120, TimeUnit.SECONDS
            );

            if (!completed) {
                process.destroyForcibly();
                process.waitFor();

                throw new VideoProcessingException(
                    FailureCode.TIMED_OUT,
                    "FFmpeg processing timed out"
                );
            }

            if (process.exitValue() != 0) {
                String log = Files.readString(logFile);
                throw new VideoProcessingException(
                    VideoProcessingException.classifyFfmpegLog(log),
                    "FFmpeg failed: " + log
                );
            }

        } catch (InterruptedException e) {
            if (process != null) {
                process.destroyForcibly();
            }

            Thread.currentThread().interrupt();
            throw e;

        } finally {
            Files.deleteIfExists(logFile);
        }
    }
}