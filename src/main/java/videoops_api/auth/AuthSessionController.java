package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/auth")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled", "videoops.auth.sessions.enabled"}, havingValue = "true")
public class AuthSessionController {
    static final String COOKIE="videoops_refresh";
    private final AuthSessionService sessions;
    public AuthSessionController(AuthSessionService sessions){this.sessions=sessions;}

    @PostMapping(value="/refresh",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AuthService.TokenResponse> refresh(@RequestHeader(value="Origin",required=false) String origin,
            @CookieValue(value=COOKIE,required=false) String raw){
        checkOrigin(origin);
        var grant=sessions.refresh(raw);
        if(grant==null)return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE,clear().toString()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE,cookie(grant).toString()).body(grant.access());
    }
    @PostMapping(value="/logout",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logout(@RequestHeader(value="Origin",required=false) String origin,
            @CookieValue(value=COOKIE,required=false) String raw){
        checkOrigin(origin);
        sessions.logout(raw);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,clear().toString()).build();
    }
    // Signs the user out on every device. Requires a valid access token (Bearer).
    @PostMapping(value="/logout-all",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logoutAll(@RequestHeader(value="Origin",required=false) String origin,
            @AuthenticationPrincipal Jwt jwt){
        checkOrigin(origin);
        sessions.logoutAll(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,clear().toString()).build();
    }
    static void checkOrigin(String origin){
        if(!"http://localhost:8080".equals(origin))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"Invalid session origin");
    }
    static ResponseCookie cookie(AuthSessionService.SessionGrant grant){
        long seconds=Math.max(0,Duration.between(Instant.now(),grant.expires()).getSeconds());
        return build(grant.refresh(),seconds);
    }
    static ResponseCookie clear(){return build("",0);}
    private static ResponseCookie build(String value,long seconds){
        // LOCAL ONLY: public deployment MUST use HTTPS, Secure cookies and the production origin.
        return ResponseCookie.from(COOKIE,value).httpOnly(true).sameSite("Strict").secure(false)
            .path("/api/v1/auth").maxAge(Duration.ofSeconds(seconds)).build();
    }
}