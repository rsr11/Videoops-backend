package videoops_api.job;

/**
 * User-facing reason a cloud job failed. Stored in render_jobs.failure_code.
 * Messages are safe to show to end users; never put internal details here.
 *
 * Permanent codes cannot succeed on a retry (the same file would fail the same way),
 * so the job is marked FAILED on the first attempt. The others are retried with backoff.
 */
public enum FailureCode {
    VIDEO_TOO_LONG(true, "This video is longer than your plan allows. Upload a shorter video."),
    UNREADABLE_VIDEO(true, "This video couldn't be read. Check that it's a valid MP4 file with a video track."),
    TIMED_OUT(true, "This video took too long to convert. Try a shorter or smaller file."),
    PROCESSING_ERROR(false, "Something went wrong while converting this video. Please try again."),
    UNKNOWN(false, "This video couldn't be converted.");

    private final boolean permanent;
    private final String message;

    FailureCode(boolean permanent, String message) {
        this.permanent = permanent;
        this.message = message;
    }

    public boolean permanent() {
        return permanent;
    }

    public String message() {
        return message;
    }

    /** Maps a stored value to a code; anything missing or unrecognised becomes UNKNOWN. */
    public static FailureCode fromStored(String value) {
        if (value == null) return UNKNOWN;
        for (FailureCode code : values()) {
            if (code.name().equals(value)) return code;
        }
        return UNKNOWN;
    }

    /** Returns the code carried by the first VideoProcessingException in the cause chain, else the fallback. */
    public static FailureCode classify(Throwable error, FailureCode fallback) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof videoops_api.video.VideoProcessingException typed) return typed.code();
            if (t.getCause() == t) break;
        }
        return fallback;
    }
}