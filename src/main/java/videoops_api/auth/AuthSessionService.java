package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled", "videoops.auth.sessions.enabled"}, havingValue = "true")
public class AuthSessionService {
    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final SecureRandom random = new SecureRandom();
    public AuthSessionService(JdbcTemplate jdbc, AuthService auth) { this.jdbc=jdbc; this.auth=auth; }

    @Transactional
    public SessionGrant create(UUID userId) {
        // Keep replay evidence until the entire session has expired. Bounded opportunistic cleanup.
        jdbc.update("""
            DELETE FROM videoops_auth_sessions WHERE id IN (
                SELECT id FROM videoops_auth_sessions WHERE expires_at <= NOW()
                ORDER BY expires_at LIMIT 50 FOR UPDATE SKIP LOCKED
            )
            """);
        UUID sid=UUID.randomUUID();
        Instant expires=jdbc.queryForObject("""
            INSERT INTO videoops_auth_sessions(id,user_id,expires_at)
            VALUES (?,?,NOW()+INTERVAL '720 hours') RETURNING expires_at
            """, (rs,n)->rs.getObject(1,OffsetDateTime.class).toInstant(),sid,userId);
        return grant(sid,userId,expires);
    }

    // Null means denied. Return normally so replay revocation COMMITS before controller responds 401.
    @Transactional
    public SessionGrant refresh(String raw) {
        LockedSession s=lock(raw);
        if(s==null || !s.active()) return null;
        String hash=hash(raw);
        // Read consumption state only AFTER acquiring the session row lock.
        int used=jdbc.update("UPDATE videoops_refresh_tokens SET consumed_at=NOW() WHERE token_hash=? AND session_id=? AND consumed_at IS NULL",hash,s.id());
        if(used!=1) {
            revoke(s.id(),"REPLAY");
            return null;
        }
        return grant(s.id(),s.userId(),s.expires());
    }

    @Transactional
    public void logout(String raw) {
        LockedSession s=lock(raw);
        if(s!=null && s.active()) revoke(s.id(),"LOGOUT");
    }

    // Revokes every unrevoked session of the user. Revocation also invalidates their access
    // tokens at once, because the JWT validator checks each token's sid against this table.
    @Transactional
    public int logoutAll(UUID userId) {
        return jdbc.update("""
            UPDATE videoops_auth_sessions SET revoked_at=NOW(),revoke_reason='LOGOUT_ALL'
            WHERE user_id=? AND revoked_at IS NULL
            """,userId);
    }

    private LockedSession lock(String raw) {
        if(raw==null || !raw.matches("[A-Za-z0-9_-]{43}")) return null;
        var ids=jdbc.query("SELECT session_id FROM videoops_refresh_tokens WHERE token_hash=?",(rs,n)->rs.getObject(1,UUID.class),hash(raw));
        if(ids.isEmpty()) return null;
        var rows=jdbc.query("""
            SELECT s.id,s.user_id,s.expires_at,
                (s.revoked_at IS NULL AND s.expires_at>clock_timestamp() AND u.auth_provider='GOOGLE' AND u.email_verified_at IS NOT NULL) AS active
            FROM videoops_auth_sessions s JOIN videoops_users u ON u.id=s.user_id
            WHERE s.id=? FOR UPDATE OF s
            """,(rs,n)->new LockedSession(rs.getObject("id",UUID.class),rs.getObject("user_id",UUID.class),rs.getObject("expires_at",OffsetDateTime.class).toInstant(),rs.getBoolean("active")),ids.getFirst());
        return rows.isEmpty()?null:rows.getFirst();
    }
    private void revoke(UUID sid,String reason) {
        jdbc.update("UPDATE videoops_auth_sessions SET revoked_at=NOW(),revoke_reason=? WHERE id=? AND revoked_at IS NULL",reason,sid);
    }
    private SessionGrant grant(UUID sid,UUID userId,Instant expires) {
        byte[] bytes=new byte[32];random.nextBytes(bytes);
        String raw=Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.update("INSERT INTO videoops_refresh_tokens(token_hash,session_id) VALUES (?,?)",hash(raw),sid);
        return new SessionGrant(auth.issueToken(userId,"GOOGLE",sid),raw,expires);
    }
    private static String hash(String raw) {
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII)));}
        catch(NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }
    private record LockedSession(UUID id,UUID userId,Instant expires,boolean active) {}
    public record SessionGrant(AuthService.TokenResponse access,String refresh,Instant expires) {
        @Override public String toString(){return "SessionGrant[redacted]";}
    }
}