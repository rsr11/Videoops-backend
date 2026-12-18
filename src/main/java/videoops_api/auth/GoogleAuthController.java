package videoops_api.auth;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import java.time.Duration;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/auth/google")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.auth.google.enabled"}, havingValue = "true")
public class GoogleAuthController {
    private static final String COOKIE = "videoops_google_nonce";
    private static final String ORIGIN = "http://localhost:8080"; // local-only milestone; no CORS
    private final GoogleChallengeService challenges;
    private final GoogleIdTokenVerifier verifier;
    private final GoogleAuthService auth;
    private final String clientId;
    public GoogleAuthController(GoogleChallengeService challenges, GoogleIdTokenVerifier verifier, GoogleAuthService auth,
            @Value("${videoops.auth.google.client-id:}") String clientId) {
        this.challenges = challenges; this.verifier = verifier; this.auth = auth; this.clientId = clientId;
    }

    @PostMapping(value="/challenge", consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String,String>> challenge(@RequestHeader(value="Origin", required=false) String origin) {
        checkOrigin(origin);
        var challenge = challenges.create();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE, cookie(challenge.browser(), 300).toString())
            .body(Map.of("nonce",challenge.nonce(),"clientId",clientId));
    }
    @PostMapping(consumes=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AuthService.TokenResponse> login(@RequestHeader(value="Origin", required=false) String origin,
            @CookieValue(value=COOKIE, required=false) String browser, @Valid @RequestBody GoogleRequest request) {
        checkOrigin(origin);
        if (browser == null || !browser.matches("[A-Za-z0-9_-]{43}")) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var identity = verifier.verify(request.idToken(), request.nonce());
        challenges.consume(request.nonce(), browser); // atomic, single-use even under concurrent submissions
        var login=auth.login(identity);
        var response=ResponseEntity.ok().cacheControl(CacheControl.noStore()).header(HttpHeaders.SET_COOKIE,cookie("",0).toString());
        if(login.grant()!=null) response.header(HttpHeaders.SET_COOKIE,AuthSessionController.cookie(login.grant()).toString());
        return response.body(login.access());
    }
    private static void checkOrigin(String origin) {
        if (!ORIGIN.equals(origin)) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Invalid sign-in origin");
    }
    private static ResponseCookie cookie(String value, int seconds) {
        return ResponseCookie.from(COOKIE,value).httpOnly(true).sameSite("Strict").secure(false)
            .path("/api/v1/auth/google").maxAge(Duration.ofSeconds(seconds)).build();
    }
    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    public ResponseEntity<Map<String,String>> invalidRequest() {
        return ResponseEntity.badRequest().cacheControl(CacheControl.noStore()).body(Map.of("error","Invalid Google credential request"));
    }
    public record GoogleRequest(@NotBlank @Size(max=16384) String idToken, @NotBlank @Size(min=43,max=43) String nonce) {
        @Override public String toString() { return "GoogleRequest[redacted]"; }
    }
}
