package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import videoops_api.api.ApiException;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled"}, havingValue = "true")
public class GoogleAuthService {
    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final ObjectProvider<AuthSessionService> sessions;
    private final long maxUsers;
    // Any fixed number works; it only has to be the same for every API instance.
    private static final long SIGNUP_LOCK = 0x56_4F_50_53L; // "VOPS"
    public GoogleAuthService(JdbcTemplate jdbc, AuthService auth, ObjectProvider<AuthSessionService> sessions,
            @Value("${videoops.site.max-users:100}") long maxUsers) {
        if (maxUsers < 1) throw new IllegalArgumentException("videoops.site.max-users must be positive");
        this.jdbc = jdbc; this.auth = auth; this.sessions=sessions; this.maxUsers = maxUsers;
    }

    @Transactional
    public LoginResult login(GoogleIdTokenVerifier.Identity identity) {
        requireSignupAllowed(identity.sub());
        jdbc.update("""
            INSERT INTO videoops_users(id,email,password_hash,auth_provider,google_sub,email_verified_at,
                last_login_at,display_name,profile_picture_url)
            VALUES (?,?,NULL,'GOOGLE',?,NOW(),NOW(),?,?) ON CONFLICT DO NOTHING
            """, UUID.randomUUID(), identity.email(), identity.sub(), identity.name(), identity.picture());
        var users = jdbc.query("""
            SELECT id,email FROM videoops_users WHERE google_sub=? AND auth_provider='GOOGLE' FOR UPDATE
            """, (rs,n) -> new Account(rs.getObject("id", UUID.class), rs.getString("email")), identity.sub());
        // A matching email is NOT proof of ownership of a pre-existing local VideoOps account.
        if (users.isEmpty() || !users.getFirst().email().equals(identity.email())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Account conflict; contact support");
        }
        UUID id = users.getFirst().id();
        jdbc.update("UPDATE videoops_users SET last_login_at=NOW(),display_name=?,profile_picture_url=? WHERE id=?",
            identity.name(), identity.picture(), id);
        var service=sessions.getIfAvailable();
        if(service==null)return new LoginResult(auth.issueToken(id,"GOOGLE"),null);
        var grant=service.create(id);
        return new LoginResult(grant.access(),grant);
    }
    // Existing Google users always sign in. A new account is created only while the site is under
    // videoops.site.max-users. The transaction-scoped advisory lock serialises concurrent sign-ups,
    // and the count runs after it, so two sign-ups at the limit cannot both get through.
    private void requireSignupAllowed(String googleSub) {
        Boolean existing = jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM videoops_users WHERE google_sub=? AND auth_provider='GOOGLE')", Boolean.class, googleSub);
        if (Boolean.TRUE.equals(existing)) return;
        jdbc.query("SELECT pg_advisory_xact_lock(?)", rs -> null, SIGNUP_LOCK);
        Long users = jdbc.queryForObject("SELECT count(*) FROM videoops_users", Long.class);
        if (users != null && users >= maxUsers) {
            throw new ApiException(HttpStatus.FORBIDDEN, "SIGNUPS_CLOSED",
                "New sign-ups are closed for now. Existing users can still sign in");
        }
    }

    public record LoginResult(AuthService.TokenResponse access, AuthSessionService.SessionGrant grant) {
        @Override public String toString(){return "LoginResult[redacted]";}
    }
    private record Account(UUID id, String email) {}
}