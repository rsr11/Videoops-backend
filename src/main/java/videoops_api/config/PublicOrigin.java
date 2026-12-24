package videoops_api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;

/**
 * The one browser origin allowed to sign in and use sessions (videoops.public.origin).
 * Local default: http://localhost:8080. Production: the https site address, e.g. https://videoops.example.com.
 * Cookies are marked Secure exactly when the origin is https.
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class PublicOrigin {
    public static final String LOCAL = "http://localhost:8080";

    private final String origin;
    private final boolean secure;

    public PublicOrigin(@Value("${videoops.public.origin:" + LOCAL + "}") String origin) {
        this.origin = validate(origin);
        this.secure = this.origin.startsWith("https://");
    }

    /** Exact browser form only: scheme://host[:port], lower case, no path, no trailing slash, no default port. */
    static String validate(String value) {
        String problem = "videoops.public.origin must look like https://videoops.example.com"
            + " (lower case, no path or trailing slash, no default port), but was: " + value;
        if (value == null || value.isBlank()) throw new IllegalStateException(problem);
        URI uri;
        try { uri = URI.create(value); }
        catch (IllegalArgumentException error) { throw new IllegalStateException(problem); }
        String scheme = uri.getScheme(), host = uri.getHost();
        int port = uri.getPort();
        boolean ok = ("https".equals(scheme) || "http".equals(scheme))
            && host != null && host.equals(host.toLowerCase(java.util.Locale.ROOT))
            && uri.getRawUserInfo() == null && uri.getRawQuery() == null && uri.getRawFragment() == null
            && (uri.getRawPath() == null || uri.getRawPath().isEmpty())
            && !("https".equals(scheme) && port == 443) && !("http".equals(scheme) && port == 80)
            && value.equals(scheme + "://" + host + (port == -1 ? "" : ":" + port));
        if (!ok) throw new IllegalStateException(problem);
        return value;
    }

    public String value() { return origin; }

    public boolean secureCookies() { return secure; }

    /** Refuses requests whose Origin header is missing or is any other site. */
    public void check(String header, String message) {
        if (!origin.equals(header)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, message);
    }
}