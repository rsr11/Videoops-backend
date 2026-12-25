package videoops_api.video;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import videoops_api.job.FailureCode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

// Uses the real ffmpeg/ffprobe, like VideoConversionIntegrationTest (CI installs them).
class VideoProbeServiceTest {
    @TempDir Path dir;
    final VideoProbeService probe = new VideoProbeService();

    Path make(String name, String... args) throws Exception {
        Path file = dir.resolve(name);
        var command = new java.util.ArrayList<>(List.of("ffmpeg", "-nostdin", "-loglevel", "error", "-y"));
        command.addAll(List.of(args));
        command.add(file.toString());
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        assertEquals(0, process.waitFor(), new String(process.getInputStream().readAllBytes()));
        return file;
    }

    @Test void readsDurationOfARealVideo() throws Exception {
        Path video = make("video.mp4", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=25", "-t", "3", "-pix_fmt", "yuv420p");
        assertEquals(3.0, probe.durationSeconds(video), 0.1);
    }

    @Test void audioOnlyFileIsUnreadable() throws Exception {
        Path audio = make("audio.mp4", "-f", "lavfi", "-i", "sine=d=2", "-c:a", "aac");
        var error = assertThrows(VideoProcessingException.class, () -> probe.durationSeconds(audio));
        assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
    }

    @Test void corruptFileIsUnreadable() throws Exception {
        Path junk = dir.resolve("junk.mp4");
        Files.write(junk, new byte[4096]);
        var error = assertThrows(VideoProcessingException.class, () -> probe.durationSeconds(junk));
        assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
    }

    @Test void onlyMp4OrMovIsReadEvenWhenTheNameSaysMp4() throws Exception {
        Path video = make("video.mp4", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=25", "-t", "2", "-pix_fmt", "yuv420p");
        Path mov = make("clip.mov", "-i", video.toString(), "-c", "copy", "-f", "mov");
        assertEquals(2.0, probe.durationSeconds(mov), 0.1);
        // A Matroska file renamed to .mp4: FFmpeg would read it if it chose the format itself.
        Path matroska = make("matroska.mp4", "-i", video.toString(), "-c", "copy", "-f", "matroska");
        var error = assertThrows(VideoProcessingException.class, () -> probe.durationSeconds(matroska));
        assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
    }

    @Test void parserNeedsAVideoStreamAndAPositiveDuration() throws Exception {
        assertEquals(12.5, VideoProbeService.parse("codec_type=video\nduration=12.500000\n"), 1e-9);
        for (String bad : List.of("duration=12.5\n", "codec_type=video\nduration=N/A\n",
                                  "codec_type=video\n", "codec_type=video\nduration=0\n")) {
            var error = assertThrows(VideoProcessingException.class, () -> VideoProbeService.parse(bad), bad);
            assertEquals(FailureCode.UNREADABLE_VIDEO, error.code());
        }
    }
}