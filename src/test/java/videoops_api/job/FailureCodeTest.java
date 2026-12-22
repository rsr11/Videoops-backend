package videoops_api.job;

import org.junit.jupiter.api.Test;
import videoops_api.video.VideoProcessingException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class FailureCodeTest {
    @Test void ffmpegInputErrorsAreUnreadableVideo() {
        assertEquals(FailureCode.UNREADABLE_VIDEO, VideoProcessingException.classifyFfmpegLog(
            "[mov,mp4,m4a,3gp,3g2,mj2 @ 0x55] moov atom not found\n/tmp/x/original.mp4: Invalid data found when processing input"));
        assertEquals(FailureCode.UNREADABLE_VIDEO, VideoProcessingException.classifyFfmpegLog(
            "Stream map '0:v:0' matches no streams."));
        assertEquals(FailureCode.UNREADABLE_VIDEO, VideoProcessingException.classifyFfmpegLog(
            "Could not find codec parameters for stream 0"));
    }

    @Test void otherFfmpegErrorsAreProcessingErrors() {
        assertEquals(FailureCode.PROCESSING_ERROR, VideoProcessingException.classifyFfmpegLog(
            "Error initializing output stream 0:0 -- Error while opening encoder"));
        assertEquals(FailureCode.PROCESSING_ERROR, VideoProcessingException.classifyFfmpegLog(""));
        assertEquals(FailureCode.PROCESSING_ERROR, VideoProcessingException.classifyFfmpegLog(null));
    }

    @Test void onlyFailuresThatCannotSucceedOnRetryArePermanent() {
        assertEquals(Set.of(FailureCode.VIDEO_TOO_LONG, FailureCode.UNREADABLE_VIDEO, FailureCode.TIMED_OUT),
            java.util.Arrays.stream(FailureCode.values()).filter(FailureCode::permanent)
                .collect(java.util.stream.Collectors.toSet()));
        assertFalse(FailureCode.PROCESSING_ERROR.permanent());
        assertFalse(FailureCode.UNKNOWN.permanent());
    }

    @Test void classifyFindsTypedFailureInCauseChain() {
        var typed = new VideoProcessingException(FailureCode.TIMED_OUT, "FFmpeg processing timed out");
        assertEquals(FailureCode.TIMED_OUT, FailureCode.classify(typed, FailureCode.UNKNOWN));
        assertEquals(FailureCode.TIMED_OUT, FailureCode.classify(new UncheckedIOException(typed), FailureCode.UNKNOWN));
        assertEquals(FailureCode.PROCESSING_ERROR, FailureCode.classify(new IOException("plain"), FailureCode.PROCESSING_ERROR));
        assertEquals(FailureCode.UNKNOWN, FailureCode.classify(null, FailureCode.UNKNOWN));
    }

    @Test void storedValuesMapSafely() {
        assertEquals(FailureCode.UNREADABLE_VIDEO, FailureCode.fromStored("UNREADABLE_VIDEO"));
        assertEquals(FailureCode.UNKNOWN, FailureCode.fromStored(null));
        assertEquals(FailureCode.UNKNOWN, FailureCode.fromStored("SOMETHING_NEW"));
    }

    @Test void messagesAreShortAndContainNoInternalTerms() {
        for (FailureCode code : FailureCode.values()) {
            String message = code.message();
            assertTrue(message.length() <= 120, code + " message too long");
            for (String internal : new String[]{"ffmpeg", "ffprobe", "s3", "exception", "sql", "stack"}) {
                assertFalse(message.toLowerCase().contains(internal), code + " mentions " + internal);
            }
            assertTrue(code.name().length() <= 32, code + " does not fit VARCHAR(32)");
        }
    }
}