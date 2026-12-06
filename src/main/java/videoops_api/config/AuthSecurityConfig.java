package videoops_api.config;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.oauth2.server.resource.web.BearerTokenAuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.util.Base64;
import java.util.UUID;
import jakarta.servlet.DispatcherType;
import videoops_api.quota.DatabaseRateLimiter;
import videoops_api.quota.QuotaRateFilter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;

@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class AuthSecurityConfig {
    public static final String ISSUER = "videoops-api";
    public static final String AUDIENCE = "videoops-client";

    @Bean
    SecurityFilterChain videoopsSecurity(
            HttpSecurity http,
            ObjectProvider<JwtDecoder> decoder,
            @Value("${videoops.auth.enabled:false}") boolean enabled,
            @Value("${server.address:}") String address,
            @Value("${videoops.ownership.enabled:false}") boolean ownershipEnabled,
            ObjectProvider<DatabaseRateLimiter> limiter,
            @Value("${videoops.quota.enabled:false}") boolean quotaEnabled,
            @Value("${videoops.rate.login-per-minute:10}") int loginRate,
            @Value("${videoops.rate.register-per-minute:5}") int registerRate,
            @Value("${videoops.rate.workspace-per-minute:60}") int workspaceRate) throws Exception {
        if (quotaEnabled && !enabled) throw new IllegalStateException("Quotas require authentication");
        if (ownershipEnabled && !enabled) {
            throw new IllegalStateException("Ownership API requires authentication");
        }
        if (enabled && !"127.0.0.1".equals(address)) {
            throw new IllegalStateException("Development auth requires server.address=127.0.0.1");
        }
        http.csrf(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .formLogin(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable)
            .requestCache(AbstractHttpConfigurer::disable)
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(e -> e.authenticationEntryPoint(new BearerTokenAuthenticationEntryPoint()));
        if (enabled) {
            http.oauth2ResourceServer(o -> o.jwt(j -> j.decoder(decoder.getObject())));
            if(quotaEnabled) http.addFilterAfter(new QuotaRateFilter(limiter.getObject(),loginRate,registerRate,workspaceRate),BearerTokenAuthenticationFilter.class);
        }
        http.authorizeHttpRequests(a -> {
            a.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll();
            a.requestMatchers(HttpMethod.GET, "/actuator/health").permitAll();
            if (enabled) {
                a.requestMatchers(HttpMethod.POST, "/api/v1/auth/register", "/api/v1/auth/login").permitAll();
                a.requestMatchers(HttpMethod.GET, "/api/v1/auth/me").authenticated();
            }
            if (enabled && ownershipEnabled) {
                a.requestMatchers(HttpMethod.POST, "/api/v1/workspace/uploads", "/api/v1/workspace/jobs").authenticated();
                a.requestMatchers(HttpMethod.GET, "/api/v1/workspace/jobs", "/api/v1/workspace/jobs/{jobId}",
                    "/api/v1/workspace/jobs/{jobId}/download-url").authenticated();
            }
            if (enabled && ownershipEnabled && quotaEnabled) a.requestMatchers(HttpMethod.GET,"/api/v1/workspace/usage").authenticated();
            // Old job/storage routes stay denied, even for authenticated users.
            a.anyRequest().denyAll();
        });
        return http.build();
    }

    @Bean
    @ConditionalOnProperty(name = "videoops.auth.enabled", havingValue = "true")
    PasswordEncoder videoopsPasswordEncoder() {
        return new BCryptPasswordEncoder(12);
    }

    @Bean
    @ConditionalOnProperty(name = "videoops.auth.enabled", havingValue = "true")
    SecretKey videoopsSigningKey(@Value("${videoops.auth.jwt-secret-base64:}") String value) {
        byte[] bytes;
        try { bytes = Base64.getDecoder().decode(value); }
        catch (IllegalArgumentException error) {
            throw new IllegalStateException("JWT key must be valid Base64");
        }
        if (bytes.length != 32) {
            throw new IllegalStateException("JWT key must decode to exactly 32 random bytes");
        }
        return new SecretKeySpec(bytes, "HmacSHA256");
    }

    @Bean
    @ConditionalOnProperty(name = "videoops.auth.enabled", havingValue = "true")
    JwtEncoder videoopsJwtEncoder(SecretKey videoopsSigningKey) {
        return NimbusJwtEncoder.withSecretKey(videoopsSigningKey).algorithm(MacAlgorithm.HS256).build();
    }

    @Bean
    @ConditionalOnProperty(name = "videoops.auth.enabled", havingValue = "true")
    JwtDecoder videoopsJwtDecoder(SecretKey videoopsSigningKey) {
        var decoder = NimbusJwtDecoder.withSecretKey(videoopsSigningKey).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> claims = jwt -> {
            boolean valid = jwt.getAudience() != null && jwt.getAudience().contains(AUDIENCE)
                    && jwt.getExpiresAt() != null && jwt.getIssuedAt() != null
                    && jwt.getExpiresAt().isAfter(java.time.Instant.now())
                    && jwt.getExpiresAt().isAfter(jwt.getIssuedAt());
            try { UUID.fromString(jwt.getSubject()); }
            catch (IllegalArgumentException | NullPointerException error) { valid = false; }
            return valid ? OAuth2TokenValidatorResult.success() : OAuth2TokenValidatorResult.failure(
                    new OAuth2Error("invalid_token", "Invalid access token claims", null));
        };
        decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(ISSUER), claims));
        return decoder;
    }
}
