package videoops_api.video;

import videoops_api.job.FailureCode;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** An IOException that also says which user-facing failure it represents. */
public class VideoProcessingException extends IOException {
    // FFmpeg messages that mean the uploaded file itself is unreadable or has no video.
    private static final List<String> INVALID_INPUT_MARKERS = List.of(
        "invalid data found when processing input",
        "moov atom not found",
        "matches no streams",
        "does not contain any stream",
        "could not find codec parameters"
    );

    private final FailureCode code;

    public VideoProcessingException(FailureCode code, String message) {
        super(message);
        this.code = Objects.requireNonNull(code);
    }

    public VideoProcessingException(FailureCode code, String message, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code);
    }

    public FailureCode code() {
        return code;
    }

    /** UNREADABLE_VIDEO when the FFmpeg log shows the input could not be read, else PROCESSING_ERROR. */
    public static FailureCode classifyFfmpegLog(String log) {
        if (log == null) return FailureCode.PROCESSING_ERROR;
        String lower = log.toLowerCase(Locale.ROOT);
        for (String marker : INVALID_INPUT_MARKERS) {
            if (lower.contains(marker)) return FailureCode.UNREADABLE_VIDEO;
        }
        return FailureCode.PROCESSING_ERROR;
    }
}