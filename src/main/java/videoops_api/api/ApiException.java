package videoops_api.api;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * An error with a stable machine-readable code for the frontend, e.g. DAILY_JOBS or PAUSED.
 * Returned as {"code": "...", "message": "..."} by ApiExceptionHandler. The message must be safe to show.
 */
public class ApiException extends ResponseStatusException {
    private final String code;

    public ApiException(HttpStatus status, String code, String message) {
        super(status, message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}