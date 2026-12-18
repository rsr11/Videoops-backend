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

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled"}, havingValue = "true")
public class GoogleAuthService {
    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final ObjectProvider<AuthSessionService> sessions;
    public GoogleAuthService(JdbcTemplate jdbc, AuthService auth, ObjectProvider<AuthSessionService> sessions) { this.jdbc = jdbc; this.auth = auth; this.sessions=sessions; }

    @Transactional
    public LoginResult login(GoogleIdTokenVerifier.Identity identity) {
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
    public record LoginResult(AuthService.TokenResponse access, AuthSessionService.SessionGrant grant) {
        @Override public String toString(){return "LoginResult[redacted]";}
    }
    private record Account(UUID id, String email) {}
}
