package videoops_api.quota;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import java.util.UUID;

@RestController
@ConditionalOnWebApplication(type=ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name={"videoops.auth.enabled","videoops.ownership.enabled","videoops.quota.enabled"},havingValue="true")
public class UsageController {
    private final QuotaService quota;
    public UsageController(QuotaService quota){this.quota=quota;}
    @GetMapping("/api/v1/workspace/usage")
    public ResponseEntity<QuotaService.Usage> usage(@AuthenticationPrincipal Jwt jwt){
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(quota.usage(UUID.fromString(jwt.getSubject())));
    }
}
