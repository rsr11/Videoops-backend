package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled"}, havingValue = "true")
public class GoogleChallengeService {
    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();
    public GoogleChallengeService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    public Challenge create() {
        // Bounded cleanup; no scheduled worker or Redis necessary.
        jdbc.update("""
            DELETE FROM videoops_google_challenges WHERE nonce_hash IN (
                SELECT nonce_hash FROM videoops_google_challenges WHERE expires_at <= NOW()
                ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED
            )
            """);
        String nonce = randomValue();
        String browser = randomValue();
        jdbc.update("INSERT INTO videoops_google_challenges(nonce_hash,browser_hash,expires_at) VALUES (?,?,NOW()+INTERVAL '5 minutes')", hash(nonce), hash(browser));
        return new Challenge(nonce,browser);
    }
    private String randomValue() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    public void consume(String nonce, String browser) {
        if (nonce == null || !nonce.matches("[A-Za-z0-9_-]{43}") || browser == null || !browser.matches("[A-Za-z0-9_-]{43}") || jdbc.update("""
            DELETE FROM videoops_google_challenges WHERE nonce_hash=? AND browser_hash=? AND expires_at>NOW()
            """, hash(nonce), hash(browser)) != 1) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid, expired or used sign-in challenge");
        }
    }
    public record Challenge(String nonce, String browser) {
        @Override public String toString() { return "Challenge[redacted]"; }
    }
    private static String hash(String nonce) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(nonce.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
