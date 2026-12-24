package videoops_api.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Real Tomcat with the prod profile: which address do per-IP rate limits see behind the reverse proxy?
 * The test client connects from 127.0.0.1, which plays the trusted proxy here.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {"videoops.public.origin=https://videoops.example.com",
        "videoops.auth.google.client-id=prod-test.apps.googleusercontent.com",
        "AWS_REGION=ap-south-1", "AWS_S3_BUCKET=videoops-forwarded-ip-test",
        "AWS_SQS_QUEUE_URL=https://sqs.ap-south-1.amazonaws.com/000000000000/videoops-forwarded-ip-test",
        "videoops.cleanup.initial-delay-ms=3600000"})
@ActiveProfiles("prod")
@Testcontainers
class ForwardedClientIpIntegrationTest {
    static final String ORIGIN = "https://videoops.example.com";
    @Container static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:17-alpine");

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", postgres::getJdbcUrl); r.add("spring.datasource.username", postgres::getUsername);
        r.add("spring.datasource.password", postgres::getPassword); r.add("spring.flyway.url", postgres::getJdbcUrl);
        r.add("spring.flyway.user", postgres::getUsername); r.add("spring.flyway.password", postgres::getPassword);
        byte[] secret = new byte[32]; new SecureRandom().nextBytes(secret);
        r.add("videoops.auth.jwt-secret-base64", () -> Base64.getEncoder().encodeToString(secret));
    }

    @MockitoBean S3Client s3;
    @MockitoBean SqsClient sqs;
    @Autowired JdbcTemplate jdbc;
    @Autowired Environment env;
    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach void setup() throws Exception {
        try (var c = Objects.requireNonNull(jdbc.getDataSource()).getConnection()) {
            assertEquals(postgres.getJdbcUrl().split("\\?", 2)[0], c.getMetaData().getURL().split("\\?", 2)[0],
                "Refusing test outside isolated PostgreSQL");
        }
        jdbc.update("DELETE FROM videoops_rate_windows");
    }

    /** Uses up the Google sign-in allowance (10 a minute) for one address, now and in the next minute. */
    void exhaustSignInLimit(String address) {
        jdbc.update("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            SELECT 'google',?,floor(extract(epoch FROM clock_timestamp())/60)::bigint + n,10
            FROM generate_series(0,1) n
            ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=EXCLUDED.hits
            """, address);
    }

    int challenge(String forwardedFor) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/auth/google/challenge"))
            .header("Origin", ORIGIN).header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("{}"));
        if (forwardedFor != null) request.header("X-Forwarded-For", forwardedFor);
        return http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test void rateLimitsUseTheClientAddressFromTheTrustedProxy() throws Exception {
        exhaustSignInLimit("203.0.113.7");
        assertEquals(429, challenge("203.0.113.7"));
        assertEquals(200, challenge("203.0.113.8"), "another client behind the same proxy is not affected");
    }

    @Test void aClientCannotFakeItsAddress() throws Exception {
        // The client sends its own X-Forwarded-For; the proxy appends the real address at the end.
        exhaustSignInLimit("198.51.100.5");
        assertEquals(429, challenge("203.0.113.99, 198.51.100.5"), "the real (right-most) address is limited");
        exhaustSignInLimit("203.0.113.50");
        assertEquals(200, challenge("203.0.113.50, 198.51.100.6"), "a faked left-most address is ignored");
    }

    @Test void withoutTheHeaderTheProxyAddressIsUsed() throws Exception {
        exhaustSignInLimit("127.0.0.1");
        assertEquals(429, challenge(null));
    }

    @Test void onlyLoopbackAndDockerNetworksAreTrusted() {
        var trusted = Pattern.compile(env.getProperty("server.tomcat.remoteip.internal-proxies"));
        for (String address : new String[] {"127.0.0.1", "172.17.0.1", "172.18.0.5", "172.31.255.254", "0:0:0:0:0:0:0:1"})
            assertTrue(trusted.matcher(address).matches(), address);
        for (String address : new String[] {"8.8.8.8", "203.0.113.7", "192.168.1.10", "10.0.0.5", "172.15.0.1",
                "172.32.0.1", "1127.0.0.1", "127.0.0.1.evil"})
            assertFalse(trusted.matcher(address).matches(), address);
    }
}