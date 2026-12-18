package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import videoops_api.config.AuthSecurityConfig;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "videoops.auth.enabled", havingValue = "true")
public class AuthService {
    private final JdbcTemplate jdbc;
    private final PasswordEncoder passwords;
    private final JwtEncoder tokens;
    private final String dummyHash;

    public AuthService(JdbcTemplate jdbc, PasswordEncoder passwords, JwtEncoder tokens) {
        this.jdbc = jdbc;
        this.passwords = passwords;
        this.tokens = tokens;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public UserResponse register(String email, String password) {
        validatePassword(password);
        String normalized = normalize(email);
        UUID id = UUID.randomUUID();
        String hash = passwords.encode(password);
        int inserted = jdbc.update("""
            INSERT INTO videoops_users (id,email,password_hash)
            VALUES (?,?,?) ON CONFLICT (email) DO NOTHING
            """, id, normalized, hash);
        if (inserted == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Email already registered");
        }
        return me(id);
    }

    public TokenResponse login(String email, String password) {
        validatePassword(password);
        var users = jdbc.query("SELECT id,password_hash FROM videoops_users WHERE email=?",
            (rs, n) -> new Credentials(rs.getObject("id", UUID.class), rs.getString("password_hash")), normalize(email));
        String hash = users.isEmpty() || users.getFirst().hash() == null ? dummyHash : users.getFirst().hash();
        boolean matches = passwords.matches(password, hash);
        if (users.isEmpty() || users.getFirst().hash() == null || !matches) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Invalid email or password");
        }
        return issueToken(users.getFirst().id(), "LOCAL");
    }

    // Package-private: called only after successful local or Google identity verification.
    TokenResponse issueToken(UUID id, String provider) {
        return issueToken(id, provider, null);
    }

    TokenResponse issueToken(UUID id, String provider, UUID sid) {
        Instant now = Instant.now();
        Instant expiry = now.plusSeconds(900);
        var builder = JwtClaimsSet.builder()
            .issuer(AuthSecurityConfig.ISSUER)
            .audience(List.of(AuthSecurityConfig.AUDIENCE))
            .subject(id.toString()).issuedAt(now).expiresAt(expiry)
            .id(UUID.randomUUID().toString()).claim("auth_provider", provider);
        if (sid != null) builder.claim("sid", sid.toString());
        JwtClaimsSet claims = builder.build();
        Jwt token = tokens.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims));
        return new TokenResponse(token.getTokenValue(), "Bearer", 900, me(id));
    }

    public UserResponse me(UUID id) {
        var rows = jdbc.query("SELECT id,email,created_at FROM videoops_users WHERE id=?",
            (rs, n) -> new UserResponse(rs.getObject("id", UUID.class), rs.getString("email"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant()), id);
        if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Account unavailable");
        return rows.getFirst();
    }

    private String normalize(String email) {
        String result = email.trim().toLowerCase(Locale.ROOT);
        if (result.length() > 254 || result.isBlank() || !StandardCharsets.US_ASCII.newEncoder().canEncode(result)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid email");
        }
        return result;
    }

    private void validatePassword(String password) {
        if (password == null || password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72
                || password.indexOf('\0') >= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Password must be at least 12 characters and at most 72 UTF-8 bytes");
        }
    }

    private record Credentials(UUID id, String hash) {}
    public record UserResponse(UUID userId, String email, Instant createdAt) {}
    public record TokenResponse(String accessToken, String tokenType, int expiresIn, UserResponse user) {}
}
