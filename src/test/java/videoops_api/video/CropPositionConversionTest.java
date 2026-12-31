package videoops_api.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

// Uses the real ffmpeg: converts a video made of coloured bands and checks which band is kept.
class CropPositionConversionTest {
    @TempDir Path dir;
    final VideoConversionService converter = new VideoConversionService();

    static byte[] run(String... args) throws Exception {
        var command = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-loglevel", "error", "-y"));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        byte[] out = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), String.join(" ", command));
        return out;
    }

    /** Red, green and blue bands: side by side ("hstack") or one below the other ("vstack"). */
    Path bands(String size, String stack) throws Exception {
        Path file = dir.resolve(stack + ".mp4");
        run("-f", "lavfi", "-i", "color=red:s=" + size + ":r=10:d=1", "-f", "lavfi", "-i", "color=lime:s=" + size + ":r=10:d=1",
            "-f", "lavfi", "-i", "color=blue:s=" + size + ":r=10:d=1", "-filter_complex", stack + "=inputs=3",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", file.toString());
        return file;
    }

    /** The main colour in the middle of the converted video. */
    String middle(Path video) throws Exception {
        byte[] p = run("-i", video.toString(), "-frames:v", "1", "-vf", "crop=2:2,scale=1:1",
            "-f", "rawvideo", "-pix_fmt", "rgb24", "-");
        int r = p[0] & 255, g = p[1] & 255, b = p[2] & 255;
        return r > g && r > b ? "red" : g > b ? "green" : "blue";
    }

    String kept(Path source, VideoPreset preset, int position) throws Exception {
        Path output = dir.resolve(preset + "-" + position + ".mp4");
        converter.convert(source, output, preset, position);
        new VideoValidationService().validate(output, preset);
        return middle(output);
    }

    @Test void wideVideoKeepsTheChosenSide() throws Exception {
        Path wide = bands("426x720", "hstack");
        for (VideoPreset preset : List.of(VideoPreset.VERTICAL, VideoPreset.SQUARE)) {
            assertEquals("red", kept(wide, preset, 0));
            assertEquals("green", kept(wide, preset, 50));
            assertEquals("blue", kept(wide, preset, 100));
        }
    }

    @Test void tallVideoKeepsTheChosenHeight() throws Exception {
        Path tall = bands("720x426", "vstack");
        assertEquals("red", kept(tall, VideoPreset.LANDSCAPE, 0));
        assertEquals("green", kept(tall, VideoPreset.LANDSCAPE, 50));
        assertEquals("blue", kept(tall, VideoPreset.LANDSCAPE, 100));
    }

    @Test void withoutAPositionTheCentreIsKept() throws Exception {
        Path output = dir.resolve("centre.mp4");
        converter.convert(bands("426x720", "hstack"), output, VideoPreset.VERTICAL);
        assertEquals("green", middle(output));
    }

    @Test void positionOutsideZeroToHundredIsRefused() {
        for (int bad : new int[] {-1, 101}) {
            assertThrows(IllegalArgumentException.class,
                () -> converter.convert(dir.resolve("in.mp4"), dir.resolve("out.mp4"), VideoPreset.VERTICAL, bad));
        }
        assertTrue(Files.notExists(dir.resolve("out.mp4")));
    }
}