package videoops_api.auth;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;
import videoops_api.cleanup.RetentionCleanupService;
import videoops_api.cleanup.StorageCleanupService;
import videoops_api.job.AutomaticOutboxDispatcher;
import videoops_api.job.CloudJobController;
import videoops_api.job.S3JobService;
import videoops_api.job.SqsJobPublisher;
import videoops_api.storage.S3UploadController;
import videoops_api.video.VideoPreset;
import videoops_api.workspace.OwnedJobCreationService;
import videoops_api.worker.WorkerPollingLoop;
import videoops_api.worker.WorkerTranscodeService;

import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Objects;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Starts the real prod profile (application-prod.properties) against an isolated PostgreSQL, with S3 and SQS mocked. */
@SpringBootTest(properties = {"videoops.public.origin=https://videoops.example.com",
    "videoops.auth.google.client-id=prod-test.apps.googleusercontent.com",
    "AWS_REGION=ap-south-1", "AWS_S3_BUCKET=videoops-prod-profile-test",
    "AWS_SQS_QUEUE_URL=https://sqs.ap-south-1.amazonaws.com/000000000000/videoops-prod-profile-test",
    "videoops.cleanup.initial-delay-ms=3600000"})
@ActiveProfiles("prod")
@Testcontainers
@Import(ProductionProfileIntegrationTest.Fakes.class)
class ProductionProfileIntegrationTest {
    static final String ORIGIN = "https://videoops.example.com";
    static final String CLIENT = "prod-test.apps.googleusercontent.com";
    static final KeyPair GOOGLE = keyPair();
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    static KeyPair keyPair() {
        try { var g = KeyPairGenerator.getInstance("RSA"); g.initialize(2048); return g.generateKeyPair(); }
        catch (GeneralSecurityException e) { throw new IllegalStateException(e); }
    }
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl); r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword); r.add("spring.flyway.url", postgres::getJdbcUrl);
        r.add("spring.flyway.user", postgres::getUsername); r.add("spring.flyway.password", postgres::getPassword);
        byte[] secret = new byte[32]; new SecureRandom().nextBytes(secret);
        r.add("videoops.auth.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(secret));
    }
    @TestConfiguration(proxyBeanMethods = false)
    static class Fakes {
        @Bean @Primary GoogleIdTokenVerifier testGoogleVerifier() {
            return new GoogleIdTokenVerifier(CLIENT, NimbusJwtDecoder.withPublicKey((RSAPublicKey) GOOGLE.getPublic()).build());
        }
    }

    @MockitoBean S3Client s3;
    @MockitoBean SqsClient sqs;
    @Autowired ApplicationContext context;
    @Autowired WebApplicationContext web;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired JdbcTemplate jdbc;
    @Autowired OwnedJobCreationService creation;
    MockMvc mvc;

    @BeforeEach void setup() throws Exception {
        try (var c = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            assertEquals(postgres.getJdbcUrl().split("\\?", 2)[0], c.getMetaData().getURL().split("\\?", 2)[0],
                "Refusing test outside isolated PostgreSQL");
        }
        jdbc.update("DELETE FROM videoops_rate_windows");
        mvc = MockMvcBuilders.webAppContextSetup(web).addFilters(security).build();
    }

    boolean has(Class<?> type) { return context.getBeanNamesForType(type).length > 0; }

    @Test void prodLoadsTheRealApiAndNothingFromDevelopmentOrTheWorker() {
        assertTrue(has(videoops_api.config.ProductionGuard.class), "the production guard must run");
        assertTrue(has(SqsJobPublisher.class) && has(AutomaticOutboxDispatcher.class), "outbox dispatcher must run in production");
        assertTrue(has(StorageCleanupService.class) && has(RetentionCleanupService.class), "cleanup and retention must run in production");
        assertFalse(has(CloudJobController.class) || has(S3UploadController.class) || has(S3JobService.class),
            "development-only routes must not load");
        assertFalse(has(WorkerPollingLoop.class) || has(WorkerTranscodeService.class), "worker beans belong to the worker profile");
        assertEquals("true", context.getEnvironment().getProperty("videoops.cleanup.dry-run"), "first deployment starts with dry runs");
    }

    @Test void onlyTheHttpsSiteMaySignIn() throws Exception {
        for (String other : new String[] {"http://localhost:8080", "http://videoops.example.com", "https://evil.example.com"}) {
            mvc.perform(post("/api/v1/auth/google/challenge").header("Origin", other)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/v1/auth/google/challenge").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden());
    }

    @Test void aNewJobIsSentToSqsRightAfterItIsSaved() throws Exception {
        UUID owner = UUID.randomUUID();
        jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",
            owner, owner + "@example.test", "fixture-not-a-login-hash");
        String key = "uploads/" + UUID.randomUUID() + ".mp4";
        jdbc.update("INSERT INTO videoops_uploads(object_key,bucket,owner_id,expected_size_bytes,upload_url_expires_at) "
            + "VALUES (?,?,?,1024,now() + interval '5 minutes')", key, "videoops-prod-profile-test", owner);
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
            .contentLength(1024L).contentType("video/mp4").eTag("\"source-etag\"").build());
        when(sqs.sendMessage(any(SendMessageRequest.class))).thenReturn(SendMessageResponse.builder().messageId("message-1").build());

        var job = creation.create(owner, key, VideoPreset.VERTICAL);

        // The backup poll first runs 30 seconds after start-up, so this send can only come from the immediate path.
        verify(sqs, timeout(5000)).sendMessage(argThat((SendMessageRequest request) ->
            request.messageBody().contains(job.id().toString())));
        String status = null;
        for (long end = System.nanoTime() + 5_000_000_000L; System.nanoTime() < end; Thread.sleep(50)) {
            status = jdbc.queryForObject("SELECT status FROM job_outbox WHERE job_id=?", String.class, job.id());
            if ("SENT".equals(status)) break;
        }
        assertEquals("SENT", status, "marked as sent, so the backup poll will not send it again");
    }

    @Test void backgroundTimersRarelyWakeTheDatabase() {
        // Each run wakes Neon for at least 5 minutes; every 6 hours keeps idle use to a few compute-hours a month.
        assertEquals("21600000", context.getEnvironment().getProperty("videoops.outbox.dispatcher.poll-delay-ms"));
        assertEquals("30000", context.getEnvironment().getProperty("videoops.outbox.dispatcher.initial-delay-ms"));
        assertEquals("21600000", context.getEnvironment().getProperty("videoops.cleanup.poll-delay-ms"));
    }

    MvcResult signInWithToken(String idToken) throws Exception {
        return mvc.perform(post("/api/v1/auth/google").header("Origin", ORIGIN).contentType(MediaType.APPLICATION_JSON)
            .content("{\"idToken\":\"" + idToken + "\",\"nonce\":\"" + "n".repeat(43) + "\"}"))
            .andExpect(status().isBadRequest()).andReturn();
    }

    @Test void oversizedJsonIsRefusedWhileItIsRead() throws Exception {
        int usersBefore = jdbc.queryForObject("SELECT count(*) FROM videoops_users", Integer.class);
        // 70,000 characters is over the 64 KB text limit: the body is refused while parsing, before it is held in memory.
        var tooLong = signInWithToken("a".repeat(70_000));
        assertInstanceOf(HttpMessageNotReadableException.class, tooLong.getResolvedException());
        // 20,000 characters is under the parsing limit, so the request reaches the normal validation (idToken max 16,384).
        var invalid = signInWithToken("a".repeat(20_000));
        assertInstanceOf(MethodArgumentNotValidException.class, invalid.getResolvedException());
        // A whole document over 1 MB is refused too, even when no single value is long.
        String padded = "{\"idToken\":\"a\"," + " ".repeat(1_100_000) + "\"nonce\":\"" + "n".repeat(43) + "\"}";
        var tooBig = mvc.perform(post("/api/v1/auth/google").header("Origin", ORIGIN)
            .contentType(MediaType.APPLICATION_JSON).content(padded)).andExpect(status().isBadRequest()).andReturn();
        assertInstanceOf(HttpMessageNotReadableException.class, tooBig.getResolvedException());
        assertEquals(usersBefore, jdbc.queryForObject("SELECT count(*) FROM videoops_users", Integer.class));
    }

    @Test void theHealthCheckDoesNotQueryTheDatabase() throws Exception {
        assertFalse(context.containsBean("dbHealthContributor"), "a database health check would wake the database");
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/actuator/health"))
            .andExpect(status().isOk());
    }

    @Test void developmentSignInPageIsNotServed() throws Exception {
        int status = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/google-auth-test.html"))
            .andReturn().getResponse().getStatus();
        assertTrue(status == 401 || status == 403, "expected 401 or 403, got " + status);
    }

    @Test void productionCookiesAreSecureFromSignInToSignOut() throws Exception {
        var challenge = mvc.perform(post("/api/v1/auth/google/challenge").header("Origin", ORIGIN)
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isOk()).andReturn().getResponse();
        String nonceCookie = cookieHeader(challenge, "videoops_google_nonce");
        assertSecure(nonceCookie, "/api/v1/auth/google");
        String nonce = JsonPath.read(challenge.getContentAsString(), "$.nonce");

        var login = mvc.perform(post("/api/v1/auth/google").header("Origin", ORIGIN)
            .cookie(new Cookie("videoops_google_nonce", value(nonceCookie))).contentType(MediaType.APPLICATION_JSON)
            .content("{\"idToken\":\"" + idToken(nonce) + "\",\"nonce\":\"" + nonce + "\"}"))
            .andExpect(status().isOk()).andReturn().getResponse();
        assertSecure(cookieHeader(login, "videoops_google_nonce"), "/api/v1/auth/google");
        String refresh = cookieHeader(login, "videoops_refresh");
        assertSecure(refresh, "/api/v1/auth");

        mvc.perform(post("/api/v1/auth/refresh").header("Origin", "http://localhost:8080")
            .cookie(new Cookie("videoops_refresh", value(refresh))).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isForbidden());
        var rotated = mvc.perform(post("/api/v1/auth/refresh").header("Origin", ORIGIN)
            .cookie(new Cookie("videoops_refresh", value(refresh))).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk()).andReturn().getResponse();
        String next = cookieHeader(rotated, "videoops_refresh");
        assertSecure(next, "/api/v1/auth");

        var logout = mvc.perform(post("/api/v1/auth/logout").header("Origin", ORIGIN)
            .cookie(new Cookie("videoops_refresh", value(next))).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isNoContent()).andReturn().getResponse();
        String cleared = cookieHeader(logout, "videoops_refresh");
        assertSecure(cleared, "/api/v1/auth");
        assertTrue(cleared.contains("Max-Age=0"), cleared);
    }

    static String cookieHeader(MockHttpServletResponse response, String name) {
        return response.getHeaders("Set-Cookie").stream().filter(h -> h.startsWith(name + "=")).findFirst()
            .orElseThrow(() -> new AssertionError("missing cookie " + name));
    }
    static String value(String header) { return header.substring(header.indexOf('=') + 1, header.indexOf(';')); }
    static void assertSecure(String header, String path) {
        assertTrue(header.contains("; Secure") && header.contains("HttpOnly") && header.contains("SameSite=Strict")
            && header.contains("Path=" + path), header);
    }
    static String idToken(String nonce) throws Exception {
        var claims = new JWTClaimsSet.Builder().issuer("https://accounts.google.com").audience(CLIENT)
            .subject(UUID.randomUUID().toString()).issueTime(Date.from(Instant.now().minusSeconds(60)))
            .expirationTime(Date.from(Instant.now().plusSeconds(300)))
            .claim("email", UUID.randomUUID().toString().replace("-", "") + "@gmail.com").claim("email_verified", true)
            .claim("nonce", nonce).claim("name", "Prod test").build();
        var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        jwt.sign(new RSASSASigner(GOOGLE.getPrivate()));
        return jwt.serialize();
    }
}