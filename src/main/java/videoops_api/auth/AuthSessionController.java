package videoops_api.auth;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import videoops_api.config.PublicOrigin;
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
    private final PublicOrigin origin;
    public AuthSessionController(AuthSessionService sessions,PublicOrigin origin){this.sessions=sessions;this.origin=origin;}

    @PostMapping(value="/refresh",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AuthService.TokenResponse> refresh(@RequestHeader(value="Origin",required=false) String requestOrigin,
            @CookieValue(value=COOKIE,required=false) String raw){
        origin.check(requestOrigin,"Invalid session origin");
        var grant=sessions.refresh(raw);
        if(grant==null)return ResponseEntity.status(HttpStatus.UNAUTHORIZED).cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE,clear(origin.secureCookies()).toString()).build();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .header(HttpHeaders.SET_COOKIE,cookie(grant,origin.secureCookies()).toString()).body(grant.access());
    }
    @PostMapping(value="/logout",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logout(@RequestHeader(value="Origin",required=false) String requestOrigin,
            @CookieValue(value=COOKIE,required=false) String raw){
        origin.check(requestOrigin,"Invalid session origin");
        sessions.logout(raw);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,clear(origin.secureCookies()).toString()).build();
    }
    // Signs the user out on every device. Requires a valid access token (Bearer).
    @PostMapping(value="/logout-all",consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logoutAll(@RequestHeader(value="Origin",required=false) String requestOrigin,
            @AuthenticationPrincipal Jwt jwt){
        origin.check(requestOrigin,"Invalid session origin");
        sessions.logoutAll(UUID.fromString(jwt.getSubject()));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,clear(origin.secureCookies()).toString()).build();
    }
    // Secure is on exactly when videoops.public.origin is https (production); local http keeps it off.
    static ResponseCookie cookie(AuthSessionService.SessionGrant grant,boolean secure){
        long seconds=Math.max(0,Duration.between(Instant.now(),grant.expires()).getSeconds());
        return build(grant.refresh(),seconds,secure);
    }
    static ResponseCookie clear(boolean secure){return build("",0,secure);}
    private static ResponseCookie build(String value,long seconds,boolean secure){
        return ResponseCookie.from(COOKIE,value).httpOnly(true).sameSite("Strict").secure(secure)
            .path("/api/v1/auth").maxAge(Duration.ofSeconds(seconds)).build();
    }
}