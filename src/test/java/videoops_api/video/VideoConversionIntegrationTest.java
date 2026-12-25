package videoops_api.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import videoops_api.job.FailureCode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VideoConversionIntegrationTest {

    @TempDir
    Path tempDir;

    private final VideoConversionService conversionService =
            new VideoConversionService();

    private final VideoValidationService validationService =
            new VideoValidationService();

    @Test
    void sourceThatOpensOtherFilesIsRefused() throws Exception {
        Path real = tempDir.resolve("real.mp4");
        generate(real);
        // A list of files to join, named like an upload. Without the input restriction FFmpeg converts real.mp4.
        Path list = tempDir.resolve("original.mp4");
        Files.writeString(list, "ffconcat version 1.0\nfile real.mp4\n");
        Path output = tempDir.resolve("rendered.mp4");

        var error = assertThrows(VideoProcessingException.class,
                () -> conversionService.convert(list, output, VideoPreset.VERTICAL));
        assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
        assertTrue(Files.notExists(output) || Files.size(output) == 0, "No output may be written");
    }

    private void generate(Path file) throws Exception {
        Process process = new ProcessBuilder("ffmpeg", "-nostdin", "-y", "-f", "lavfi",
                "-i", "testsrc2=size=640x360:rate=24", "-t", "1", "-an", "-c:v", "libx264",
                "-preset", "ultrafast", "-pix_fmt", "yuv420p", file.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            fail("Source video generation timed out");
        }
        assertEquals(0, process.exitValue(), "Source video generation failed");
    }

    @ParameterizedTest
    @EnumSource(VideoPreset.class)
    void shouldConvertVideoForEveryPreset(
            VideoPreset preset
    ) throws Exception {

        Path input = tempDir.resolve("input.mp4");
        Path output = tempDir.resolve(
                preset.name().toLowerCase() + ".mp4"
        );

        // Generate a synthetic one-second source video
        ProcessBuilder builder = new ProcessBuilder(
                "ffmpeg",
                "-nostdin",
                "-y",
                "-f", "lavfi",
                "-i", "testsrc2=size=640x360:rate=24",
                "-t", "1",
                "-an",
                "-c:v", "libx264",
                "-preset", "ultrafast",
                "-pix_fmt", "yuv420p",
                input.toString()
        );

        builder.redirectOutput(
                ProcessBuilder.Redirect.DISCARD
        );
        builder.redirectError(
                ProcessBuilder.Redirect.DISCARD
        );

        Process process = builder.start();

        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor();
            fail("Source video generation timed out");
        }

        assertEquals(
                0,
                process.exitValue(),
                "Source video generation failed"
        );

        // Convert using the selected preset
        conversionService.convert(input, output, preset);

        // Verify resolution, codec and duration
        assertDoesNotThrow(
                () -> validationService.validate(output, preset)
        );
    }
}