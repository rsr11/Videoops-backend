package videoops_api.auth;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;

@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled"}, havingValue = "true")
public class GoogleIdTokenVerifier {
    private static final String GOOGLE_KEYS = "https://www.googleapis.com/oauth2/v3/certs";
    private final JwtDecoder decoder; // Deliberately NOT a Spring JwtDecoder bean: separate trust boundary.
    private final String clientId;

    @Autowired
    public GoogleIdTokenVerifier(@Value("${videoops.auth.google.client-id:}") String clientId) {
        this(clientId, NimbusJwtDecoder.withJwkSetUri(GOOGLE_KEYS)
            .jwsAlgorithm(SignatureAlgorithm.RS256).build());
    }

    // Package-private seam for cryptographic tests with local RSA public keys.
    GoogleIdTokenVerifier(String clientId, JwtDecoder decoder) {
        if (clientId == null || !clientId.matches("[A-Za-z0-9-]+\\.apps\\.googleusercontent\\.com")) {
            throw new IllegalStateException("Set GOOGLE_CLIENT_ID to the Web OAuth client ID");
        }
        this.clientId = clientId;
        this.decoder = decoder;
    }

    public Identity verify(String idToken, String nonce) {
        if (idToken == null || idToken.length() > 16384 || nonce == null) throw invalid();
        try {
            Jwt jwt = decoder.decode(idToken);
            String issuer = jwt.getClaimAsString("iss");
            String sub = jwt.getSubject();
            String email = jwt.getClaimAsString("email");
            String returnedNonce = jwt.getClaimAsString("nonce");
            String azp = jwt.getClaimAsString("azp");
            Instant now = Instant.now();
            if (!("https://accounts.google.com".equals(issuer) || "accounts.google.com".equals(issuer))
                    || jwt.getAudience() == null || jwt.getAudience().size() != 1
                    || !jwt.getAudience().contains(clientId) || (azp != null && !clientId.equals(azp))
                    || jwt.getExpiresAt() == null || !jwt.getExpiresAt().isAfter(now)
                    || jwt.getIssuedAt() == null || jwt.getIssuedAt().isAfter(now.plusSeconds(60))
                    || !jwt.getExpiresAt().isAfter(jwt.getIssuedAt())
                    || sub == null || sub.isBlank() || sub.length() > 255
                    || !Boolean.TRUE.equals(jwt.getClaim("email_verified"))
                    || returnedNonce == null || !MessageDigest.isEqual(nonce.getBytes(StandardCharsets.UTF_8),
                        returnedNonce.getBytes(StandardCharsets.UTF_8))) throw invalid();
            // MVP: Gmail only. Do not assume Google controls third-party email domains.
            if (email == null || email.length() > 254 || !email.matches("(?i)[a-z0-9.]+@gmail\\.com")) throw invalid();
            String name = optional(jwt.getClaimAsString("name"), 200);
            String picture = optional(jwt.getClaimAsString("picture"), 2048);
            if (picture != null && !picture.startsWith("https://")) picture = null;
            return new Identity(sub, email.toLowerCase(Locale.ROOT), name, picture);
        } catch (JwtException | IllegalArgumentException | ClassCastException e) {
            // Never attach the decoder's exception/token to client-visible errors.
            throw invalid();
        }
    }
    private static String optional(String value, int max) {
        return value == null || value.length() > max ? null : value;
    }
    private static ResponseStatusException invalid() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Google identity verification failed");
    }
    public record Identity(String sub, String email, String name, String picture) {}
}
