package videoops_api.auth;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import videoops_api.config.AuthSecurityConfig;

import javax.crypto.spec.SecretKeySpec;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
    "videoops.auth.enabled=true",
    "server.address=127.0.0.1",
    "videoops.outbox.dispatcher.enabled=false",
    "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false",
    "videoops.storage.download.enabled=false",
    "videoops.jobs.query.enabled=false"
})
@ActiveProfiles("test")
@Testcontainers
class AuthIntegrationTest {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");
    private static final String PASSWORD = "Test-only-password-123!";
    private static final String SECRET = Base64.getEncoder().encodeToString(randomKey());

    private static byte[] randomKey() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("spring.flyway.url", postgres::getJdbcUrl);
        registry.add("spring.flyway.user", postgres::getUsername);
        registry.add("spring.flyway.password", postgres::getPassword);
        registry.add("videoops.auth.jwt-secret-base64", () -> SECRET);
    }

    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder encoder;
    @Autowired PasswordEncoder passwords;
    private MockMvc mvc;

    @BeforeEach
    void setup() throws Exception {
        try (var connection = java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            assertEquals(postgres.getJdbcUrl().split("\\?", 2)[0], connection.getMetaData().getURL().split("\\?", 2)[0],
                "Refusing auth tests outside isolated PostgreSQL");
        }
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
    }

    private String email() { return UUID.randomUUID() + "@example.test"; }
    private String body(String email, String password) {
        // All test values are controlled and contain no JSON metacharacters.
        return "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
    }
    private UUID register(String email) throws Exception {
        var result = mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content(body(email, PASSWORD)))
            .andExpect(status().isCreated()).andExpect(jsonPath("$.passwordHash").doesNotExist())
            .andReturn();
        return UUID.fromString(JsonPath.read(result.getResponse().getContentAsString(), "$.userId"));
    }
    private String login(String email) throws Exception {
        var result = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content(body(email, PASSWORD))).andExpect(status().isOk())
            .andExpect(jsonPath("$.tokenType").value("Bearer"))
            .andExpect(jsonPath("$.expiresIn").value(900))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(), "$.accessToken");
    }
    private String sign(JwtEncoder signer, UUID id, String issuer, String audience, Instant issued, Instant expires) {
        return signer.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
            JwtClaimsSet.builder().issuer(issuer).audience(List.of(audience)).subject(id.toString())
                .issuedAt(issued).expiresAt(expires).id(UUID.randomUUID().toString()).build())).getTokenValue();
    }

    @Test void registrationStoresHashAndNormalizedEmail() throws Exception {
        String email = email();
        UUID id = register(email.toUpperCase(java.util.Locale.ROOT));
        var row = jdbc.queryForMap("SELECT email,password_hash FROM videoops_users WHERE id=?", id);
        assertEquals(email, row.get("email"));
        String hash = (String) row.get("password_hash");
        assertNotEquals(PASSWORD, hash);
        assertTrue(passwords.matches(PASSWORD, hash));
    }
    @Test void duplicateEmailReturns409EvenWithDifferentCase() throws Exception {
        String email = email(); register(email);
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content(body(email.toUpperCase(java.util.Locale.ROOT), PASSWORD))).andExpect(status().isConflict());
    }
    @Test void shortPasswordReturns400() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content(body(email(), "short"))).andExpect(status().isBadRequest());
    }
    @Test void multibytePasswordOver72BytesReturns400() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(new MediaType("application", "json", java.nio.charset.StandardCharsets.UTF_8))
            .content(body(email(), "é".repeat(40)))).andExpect(status().isBadRequest());
    }
    @Test void invalidEmailReturns400() throws Exception {
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
            .content(body("not-an-email", PASSWORD))).andExpect(status().isBadRequest());
    }
    @Test void loginAndMeIdentifyRegisteredUser() throws Exception {
        String email = email(); UUID id = register(email); String token = login(email);
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
            .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value(id.toString()))
            .andExpect(jsonPath("$.email").value(email)).andExpect(jsonPath("$.passwordHash").doesNotExist());
    }
    @Test void wrongPasswordReturns401() throws Exception {
        String email = email(); register(email);
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content(body(email, "wrong-password-123"))).andExpect(status().isUnauthorized());
    }
    @Test void unknownEmailReturns401() throws Exception {
        mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
            .content(body(email(), PASSWORD))).andExpect(status().isUnauthorized());
    }
    @Test void meWithoutTokenReturns401() throws Exception {
        mvc.perform(get("/api/v1/auth/me")).andExpect(status().isUnauthorized());
    }
    @Test void malformedTokenReturns401() throws Exception {
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer not.a.jwt"))
            .andExpect(status().isUnauthorized());
    }
    @Test void expiredTokenReturns401() throws Exception {
        UUID id = register(email()); Instant now = Instant.now();
        String token = sign(encoder, id, AuthSecurityConfig.ISSUER, AuthSecurityConfig.AUDIENCE, now.minusSeconds(1000), now.minusSeconds(1));
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void wrongSigningKeyReturns401() throws Exception {
        UUID id = register(email()); Instant now = Instant.now();
        JwtEncoder other = NimbusJwtEncoder.withSecretKey(new SecretKeySpec(randomKey(), "HmacSHA256"))
            .algorithm(MacAlgorithm.HS256).build();
        String token = sign(other, id, AuthSecurityConfig.ISSUER, AuthSecurityConfig.AUDIENCE, now, now.plusSeconds(900));
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void wrongAudienceReturns401() throws Exception {
        UUID id = register(email()); Instant now = Instant.now();
        String token = sign(encoder, id, AuthSecurityConfig.ISSUER, "another-service", now, now.plusSeconds(900));
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void wrongIssuerReturns401() throws Exception {
        UUID id = register(email()); Instant now = Instant.now();
        String token = sign(encoder, id, "another-issuer", AuthSecurityConfig.AUDIENCE, now, now.plusSeconds(900));
        mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token)).andExpect(status().isUnauthorized());
    }
    @Test void authenticatedUserCannotAccessUnownedJobOrStorageRoutes() throws Exception {
        String email = email(); register(email); String token = login(email);
        mvc.perform(get("/api/v1/jobs/cloud").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/storage/dev/upload-url").header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
    }
    @Test void anonymousUserCannotAccessJobRoutes() throws Exception {
        mvc.perform(get("/api/v1/jobs/cloud")).andExpect(status().isUnauthorized());
    }
}

// https://sqs.ap-south-1.amazonaws.com/432642185621/videoops-render-smoke-20261206092949


// $env:AWS_PROFILE = "videoops-iam"
// $env:AWS_REGION = "ap-south-1"
// $env:AWS_SQS_QUEUE_URL = "https://sqs.ap-south-1.amazonaws.com/432642185621/videoops-render-smoke-20261206092949"

// $env:SPRING_PROFILES_ACTIVE = "local"
// $env:SERVER_ADDRESS = "127.0.0.1"

// $env:VIDEOOPS_AUTH_ENABLED = "true"
// $env:VIDEOOPS_OWNERSHIP_ENABLED = "true"
// $env:VIDEOOPS_QUOTA_ENABLED = "true"

// $env:VIDEOOPS_CLEANUP_ENABLED = "false"

// .\mvnw.cmd spring-boot:run



// {
//   "Version": "2012-10-17",
//   "Statement": [
//     {
//       "Sid": "CheckVideoOpsBucketVersioning",
//       "Effect": "Allow",
//       "Action": "s3:GetBucketVersioning",
//       "Resource": "arn:aws:s3:::videoops-dev-432642185621-ap-south-1-an"
//     },
//     {
//       "Sid": "DeleteDisposableTestUpload",
//       "Effect": "Allow",
//       "Action": "s3:DeleteObject",
//       "Resource": "arn:aws:s3:::videoops-dev-432642185621-ap-south-1-an/uploads/YOUR_TEST_UUID.mp4"
//     }
//   ]
// }
