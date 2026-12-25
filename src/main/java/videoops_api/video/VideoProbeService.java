package videoops_api.video;

import org.springframework.stereotype.Service;
import videoops_api.job.FailureCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Reads the duration of a downloaded source video with ffprobe, on the server.
 * The browser's own duration is never trusted. A file ffprobe cannot read, or one
 * without a video stream, is UNREADABLE_VIDEO.
 */
@Service
public class VideoProbeService {

    /**
     * Options placed before every uploaded source file given to ffprobe or ffmpeg: read it only as MP4/MOV
     * (the only format the site accepts) and only from the local disk. Without them FFmpeg picks the format
     * from the file's contents, so a file named .mp4 could be another container, a playlist or a list of
     * other files to open. FFmpeg 6.1 already refuses the known tricks; this keeps it that way.
     */
    public static final List<String> SOURCE_INPUT_OPTIONS = List.of("-protocol_whitelist", "file", "-f", "mov");

    public double durationSeconds(Path input) throws IOException, InterruptedException {
        Path report = Files.createTempFile("videoops-probe-", ".txt");
        try {
            List<String> command = new ArrayList<>(List.of(
                "ffprobe",
                "-v", "error",
                "-select_streams", "v:0",
                "-show_entries", "stream=codec_type:format=duration",
                "-of", "default=noprint_wrappers=1"
            ));
            command.addAll(SOURCE_INPUT_OPTIONS);
            command.add(input.toString());
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectErrorStream(true);
            builder.redirectOutput(report.toFile());
            Process process = builder.start();
            try {
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor();
                    throw new VideoProcessingException(FailureCode.UNREADABLE_VIDEO, "Source probe timed out");
                }
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw e;
            }
            String result = Files.readString(report);
            if (process.exitValue() != 0) {
                throw new VideoProcessingException(FailureCode.UNREADABLE_VIDEO, "ffprobe failed: " + result);
            }
            return parse(result);
        } finally {
            Files.deleteIfExists(report);
        }
    }

    static double parse(String result) throws VideoProcessingException {
        boolean video = false;
        String duration = null;
        for (String line : result.split("\\R")) {
            if (line.equals("codec_type=video")) video = true;
            if (line.startsWith("duration=")) duration = line.substring("duration=".length());
        }
        if (!video) throw new VideoProcessingException(FailureCode.UNREADABLE_VIDEO, "Source has no video stream");
        try {
            double seconds = Double.parseDouble(duration);
            if (!Double.isFinite(seconds) || seconds <= 0) throw new NumberFormatException();
            return seconds;
        } catch (NumberFormatException | NullPointerException e) {
            throw new VideoProcessingException(FailureCode.UNREADABLE_VIDEO, "Source duration unavailable", e);
        }
    }
}