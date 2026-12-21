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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import videoops_api.config.AuthSecurityConfig;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"videoops.auth.enabled=true", "videoops.auth.google.enabled=true", "videoops.auth.sessions.enabled=true", "videoops.rate.session-per-minute=30",
    "videoops.auth.google.client-id=local-test.apps.googleusercontent.com", "videoops.ownership.enabled=true",
    "videoops.quota.enabled=true", "videoops.rate.google-per-minute=10", "server.address=127.0.0.1",
    "AWS_S3_BUCKET=videoops-isolation-test", "videoops.cleanup.enabled=false",
    "videoops.outbox.dispatcher.enabled=false", "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false", "videoops.storage.download.enabled=false", "videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(AuthSessionIntegrationTest.Fakes.class)
class AuthSessionIntegrationTest {
    static final String CLIENT="local-test.apps.googleusercontent.com";
    static final String ORIGIN="http://localhost:8080";
    static final String PATH="/api/v1/auth/google";
    static final KeyPair GOOGLE=keyPair(), OTHER=keyPair();
    static final String SECRET=secret();
    @Container static PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    static KeyPair keyPair(){try{var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);return generator.generateKeyPair();}catch(GeneralSecurityException e){throw new IllegalStateException(e);}}
    static String secret(){byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getEncoder().encodeToString(bytes);}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username",postgres::getUsername);
        r.add("spring.datasource.password",postgres::getPassword);r.add("spring.flyway.url",postgres::getJdbcUrl);
        r.add("spring.flyway.user",postgres::getUsername);r.add("spring.flyway.password",postgres::getPassword);
        r.add("videoops.auth.jwt-secret-base64",()->SECRET);
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class Fakes {
        @Bean @Primary GoogleIdTokenVerifier localGoogleVerifier(){
            return new GoogleIdTokenVerifier(CLIENT,NimbusJwtDecoder.withPublicKey((RSAPublicKey)GOOGLE.getPublic()).build());
        }
        @Bean S3Client s3Client(){return mock(S3Client.class);}
        @Bean(destroyMethod="close") S3Presigner s3Presigner(){return S3Presigner.builder().region(Region.AP_SOUTH_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-access-key","test-secret-key"))).build();}
    }
    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtEncoder encoder;
    MockMvc mvc;
    @BeforeEach void setup() throws Exception {
        try(var c=Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            assertEquals(postgres.getJdbcUrl().split("\\?",2)[0],c.getMetaData().getURL().split("\\?",2)[0],"Refusing test outside isolated PostgreSQL");
        }
        // Clear rate buckets in this isolated database so tests are independent.
        jdbc.update("DELETE FROM videoops_rate_windows WHERE scope IN ('google','session') AND subject='127.0.0.1'");
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
    }
    String email(){return UUID.randomUUID().toString().replace("-","")+"@gmail.com";}
    String subject(){return UUID.randomUUID().toString();}
    record Challenge(String nonce,Cookie browser){}
    Challenge challenge() throws Exception {
        var res=mvc.perform(post(PATH+"/challenge").header("Origin",ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isOk()).andExpect(header().string("Cache-Control","no-store")).andReturn().getResponse();
        String nonce=JsonPath.read(res.getContentAsString(),"$.nonce");
        String raw=Objects.requireNonNull(res.getHeader("Set-Cookie"));
        String value=raw.substring(raw.indexOf('=')+1,raw.indexOf(';'));
        assertTrue(raw.contains("HttpOnly"));assertTrue(raw.contains("SameSite=Strict"));assertNotEquals(nonce,value);
        return new Challenge(nonce,new Cookie("videoops_google_nonce",value));
    }
    String token(Challenge c,String sub,String email) throws Exception {
        return signed(GOOGLE,c.nonce(),sub,email,true,CLIENT,"https://accounts.google.com",Instant.now().plusSeconds(300));
    }
    String signed(KeyPair key,String nonce,String sub,String email,boolean verified,String aud,String iss,Instant expires) throws Exception {
        var claims=new JWTClaimsSet.Builder().issuer(iss).audience(aud).subject(sub)
            .issueTime(Date.from(Instant.now().minusSeconds(60))).expirationTime(Date.from(expires))
            .claim("email",email).claim("email_verified",verified).claim("nonce",nonce).claim("name","Test user").build();
        var jwt=new SignedJWT(new JWSHeader(JWSAlgorithm.RS256),claims);
        jwt.sign(new RSASSASigner(key.getPrivate()));return jwt.serialize();
    }
    ResultActions submit(Challenge c,String token) throws Exception {
        return mvc.perform(post(PATH).header("Origin",ORIGIN).cookie(c.browser()).contentType(MediaType.APPLICATION_JSON)
            .content("{\"idToken\":\""+token+"\",\"nonce\":\""+c.nonce()+"\"}"));
    }
    static final String REFRESH="/api/v1/auth/refresh", LOGOUT="/api/v1/auth/logout";
    record Grant(String access,String refresh) { @Override public String toString(){return "Grant[redacted]";} }
    Grant read(org.springframework.mock.web.MockHttpServletResponse res) throws Exception {
        String raw=res.getHeaders("Set-Cookie").stream().filter(x->x.startsWith("videoops_refresh=")).findFirst().orElseThrow();
        assertTrue(raw.contains("HttpOnly"));assertTrue(raw.contains("SameSite=Strict"));assertTrue(raw.contains("Path=/api/v1/auth"));
        String value=raw.substring(raw.indexOf('=')+1,raw.indexOf(';'));
        assertTrue(value.matches("[A-Za-z0-9_-]{43}"));
        assertFalse(res.getContentAsString().contains(value));
        return new Grant(JsonPath.read(res.getContentAsString(),"$.accessToken"),value);
    }
    Grant login(String sub,String email) throws Exception {
        var c=challenge();return read(submit(c,token(c,sub,email)).andExpect(status().isOk()).andReturn().getResponse());
    }
    Grant login() throws Exception {return login(subject(),email());}
    ResultActions session(String path,String raw,String origin) throws Exception {
        var req=post(path).contentType(MediaType.APPLICATION_JSON).content("{}");
        if(origin!=null)req.header("Origin",origin);
        if(raw!=null)req.cookie(new Cookie("videoops_refresh",raw));
        return mvc.perform(req);
    }
    Grant rotate(Grant g) throws Exception {return read(session(REFRESH,g.refresh(),ORIGIN).andExpect(status().isOk()).andReturn().getResponse());}
    ResultActions me(Grant g) throws Exception {return mvc.perform(get("/api/v1/auth/me").header("Authorization","Bearer "+g.access()));}
    UUID sid(Grant g) throws Exception {return UUID.fromString(com.nimbusds.jwt.SignedJWT.parse(g.access()).getJWTClaimsSet().getStringClaim("sid"));}
    String sub(Grant g) throws Exception {return com.nimbusds.jwt.SignedJWT.parse(g.access()).getJWTClaimsSet().getSubject();}
    String hash(String raw) throws Exception {return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));}
    @Test void loginCreatesHashedSession() throws Exception {
        Grant g=login();me(g).andExpect(status().isOk());
        assertEquals(hash(g.refresh()),jdbc.queryForObject("SELECT token_hash FROM videoops_refresh_tokens WHERE session_id=?",String.class,sid(g)));
        assertEquals(UUID.fromString(sub(g)),jdbc.queryForObject("SELECT user_id FROM videoops_auth_sessions WHERE id=?",UUID.class,sid(g)));
    }
    @Test void refreshRotatesAndPreservesIdentity() throws Exception {
        Grant a=login(),b=rotate(a);assertNotEquals(a.refresh(),b.refresh());assertNotEquals(a.access(),b.access());assertEquals(sid(a),sid(b));assertEquals(sub(a),sub(b));
        me(b).andExpect(status().isOk());assertEquals(1,jdbc.queryForObject("SELECT count(*) FROM videoops_refresh_tokens WHERE session_id=? AND consumed_at IS NOT NULL",Integer.class,sid(a)));
    }
    @Test void replayCommitsRevocation() throws Exception {
        Grant a=login(),b=rotate(a);session(REFRESH,a.refresh(),ORIGIN).andExpect(status().isUnauthorized());
        assertEquals("REPLAY",jdbc.queryForObject("SELECT revoke_reason FROM videoops_auth_sessions WHERE id=?",String.class,sid(a)));
        session(REFRESH,b.refresh(),ORIGIN).andExpect(status().isUnauthorized());me(a).andExpect(status().isUnauthorized());me(b).andExpect(status().isUnauthorized());
    }
    @Test void logoutRevokesAllAccessTokensInSession() throws Exception {
        Grant a=login(),b=rotate(a);session(LOGOUT,b.refresh(),ORIGIN).andExpect(status().isNoContent()).andExpect(header().string("Set-Cookie",org.hamcrest.Matchers.containsString("Max-Age=0")));
        me(a).andExpect(status().isUnauthorized());me(b).andExpect(status().isUnauthorized());session(REFRESH,b.refresh(),ORIGIN).andExpect(status().isUnauthorized());
    }
    @Test void independentDeviceSessions() throws Exception {
        String subject=subject(),email=email();Grant a=login(subject,email),b=login(subject,email);assertEquals(sub(a),sub(b));assertNotEquals(sid(a),sid(b));
        session(LOGOUT,a.refresh(),ORIGIN).andExpect(status().isNoContent());me(b).andExpect(status().isOk());me(a).andExpect(status().isUnauthorized());
    }
    @Test void missingOrUnknownRefreshRejected() throws Exception {
        session(REFRESH,null,ORIGIN).andExpect(status().isUnauthorized());session(REFRESH,"A".repeat(43),ORIGIN).andExpect(status().isUnauthorized());session(REFRESH,"invalid",ORIGIN).andExpect(status().isUnauthorized());
    }
    @Test void logoutIsIdempotent() throws Exception {
        Grant g=login();session(LOGOUT,g.refresh(),ORIGIN).andExpect(status().isNoContent());session(LOGOUT,g.refresh(),ORIGIN).andExpect(status().isNoContent());session(LOGOUT,null,ORIGIN).andExpect(status().isNoContent());
    }
    @Test void crossOriginAndMissingOriginRejected() throws Exception {
        Grant g=login();session(REFRESH,g.refresh(),"https://wrong.example").andExpect(status().isForbidden());session(LOGOUT,g.refresh(),null).andExpect(status().isForbidden());me(g).andExpect(status().isOk());
    }
    @Test void absoluteExpiryNotExtended() throws Exception {
        Grant a=login();var expiry=jdbc.queryForObject("SELECT expires_at FROM videoops_auth_sessions WHERE id=?",java.time.OffsetDateTime.class,sid(a));Grant b=rotate(a);
        assertEquals(expiry,jdbc.queryForObject("SELECT expires_at FROM videoops_auth_sessions WHERE id=?",java.time.OffsetDateTime.class,sid(b)));
    }
    @Test void expiredSessionRejectsBothCredentials() throws Exception {
        Grant g=login();jdbc.update("UPDATE videoops_auth_sessions SET created_at=NOW()-INTERVAL '31 days',expires_at=NOW()-INTERVAL '1 day' WHERE id=?",sid(g));
        session(REFRESH,g.refresh(),ORIGIN).andExpect(status().isUnauthorized());me(g).andExpect(status().isUnauthorized());
    }
    @Test void preSessionGoogleJwtRejected() throws Exception {
        Grant g=login();Instant now=Instant.now();String jwt=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE)).subject(sub(g)).issuedAt(now).expiresAt(now.plusSeconds(900)).claim("auth_provider","GOOGLE").build())).getTokenValue();
        me(new Grant(jwt,g.refresh())).andExpect(status().isUnauthorized());
    }
    @Test void sidMustBelongToSubject() throws Exception {
        Grant a=login(),b=login();Instant now=Instant.now();String jwt=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE)).subject(sub(a)).issuedAt(now).expiresAt(now.plusSeconds(900)).claim("auth_provider","GOOGLE").claim("sid",sid(b).toString()).build())).getTokenValue();
        me(new Grant(jwt,a.refresh())).andExpect(status().isUnauthorized());
    }
    @Test void concurrentRefreshRevokesFamily() throws Exception {
        Grant g=login();var gate=new java.util.concurrent.CountDownLatch(1);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            java.util.concurrent.Callable<Integer> call=()->{gate.await();return session(REFRESH,g.refresh(),ORIGIN).andReturn().getResponse().getStatus();};
            var a=pool.submit(call);var b=pool.submit(call);gate.countDown();
            assertEquals(Set.of(200,401),Set.of(a.get(20,java.util.concurrent.TimeUnit.SECONDS),b.get(20,java.util.concurrent.TimeUnit.SECONDS)));
        }
        me(g).andExpect(status().isUnauthorized());assertEquals("REPLAY",jdbc.queryForObject("SELECT revoke_reason FROM videoops_auth_sessions WHERE id=?",String.class,sid(g)));
    }
    @Test void refreshRateLimitApplied() throws Exception {
        Grant g=login();jdbc.update("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            SELECT 'session','127.0.0.1',floor(extract(epoch FROM clock_timestamp())/60)::bigint+n,30
            FROM generate_series(0,1) n ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=30
            """);
        session(REFRESH,g.refresh(),ORIGIN).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After","60"));
    }
    @Test void expiredSessionsCleanedOnLogin() throws Exception {
        Grant g=login();jdbc.update("UPDATE videoops_auth_sessions SET created_at=NOW()-INTERVAL '31 days',expires_at=NOW()-INTERVAL '1 day' WHERE id=?",sid(g));login();
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM videoops_refresh_tokens WHERE session_id=?",Integer.class,sid(g)));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM videoops_auth_sessions WHERE id=?",Integer.class,sid(g)));
    }
    @Test void workspaceAuthorizationRevokedOnLogout() throws Exception {
        Grant g=login();String path="/api/v1/workspace/usage";
        mvc.perform(get(path).header("Authorization","Bearer "+g.access())).andExpect(status().isOk());
        session(LOGOUT,g.refresh(),ORIGIN).andExpect(status().isNoContent());
        mvc.perform(get(path).header("Authorization","Bearer "+g.access())).andExpect(status().isUnauthorized());
    }
    @Test void expiredAccessJwtDoesNotPreventCookieRefresh() throws Exception {
        Grant g=login();Instant now=Instant.now();String jwt=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE)).subject(sub(g)).issuedAt(now.minusSeconds(1000)).expiresAt(now.minusSeconds(100)).claim("auth_provider","GOOGLE").claim("sid",sid(g).toString()).build())).getTokenValue();
        me(new Grant(jwt,g.refresh())).andExpect(status().isUnauthorized());
        Grant rotated=rotate(g);me(rotated).andExpect(status().isOk());
    }

    // ---- Sign out everywhere (feature 3) ----
    static final String LOGOUT_ALL="/api/v1/auth/logout-all";
    ResultActions logoutAll(Grant g,String origin) throws Exception {
        var req=post(LOGOUT_ALL).contentType(MediaType.APPLICATION_JSON).content("{}");
        if(g!=null)req.header("Authorization","Bearer "+g.access());
        if(origin!=null)req.header("Origin",origin);
        return mvc.perform(req);
    }
    @Test void logoutAllRevokesEverySessionOfTheUser() throws Exception {
        String sub=subject(),email=email();
        Grant laptop=login(sub,email),phone=login(sub,email),phoneRotated=rotate(phone);
        assertNotEquals(sid(laptop),sid(phone));
        logoutAll(laptop,ORIGIN).andExpect(status().isNoContent())
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(header().string("Set-Cookie",org.hamcrest.Matchers.containsString("Max-Age=0")));
        // Access tokens die at once (sid check), not after their 15-minute expiry.
        me(laptop).andExpect(status().isUnauthorized());me(phone).andExpect(status().isUnauthorized());me(phoneRotated).andExpect(status().isUnauthorized());
        session(REFRESH,laptop.refresh(),ORIGIN).andExpect(status().isUnauthorized());
        session(REFRESH,phoneRotated.refresh(),ORIGIN).andExpect(status().isUnauthorized());
        assertEquals(List.of("LOGOUT_ALL","LOGOUT_ALL"),jdbc.queryForList(
            "SELECT revoke_reason FROM videoops_auth_sessions WHERE id IN (?,?) ORDER BY id",String.class,sid(laptop),sid(phone)));
    }
    @Test void logoutAllLeavesOtherUsersSignedIn() throws Exception {
        Grant mine=login(),other=login();
        logoutAll(mine,ORIGIN).andExpect(status().isNoContent());
        me(other).andExpect(status().isOk());
        Grant rotated=rotate(other);me(rotated).andExpect(status().isOk());
        assertNull(jdbc.queryForObject("SELECT revoke_reason FROM videoops_auth_sessions WHERE id=?",String.class,sid(other)));
    }
    @Test void logoutAllKeepsEarlierRevokeReasons() throws Exception {
        String sub=subject(),email=email();
        Grant old=login(sub,email),current=login(sub,email);
        session(LOGOUT,old.refresh(),ORIGIN).andExpect(status().isNoContent());
        logoutAll(current,ORIGIN).andExpect(status().isNoContent());
        assertEquals("LOGOUT",jdbc.queryForObject("SELECT revoke_reason FROM videoops_auth_sessions WHERE id=?",String.class,sid(old)));
        assertEquals("LOGOUT_ALL",jdbc.queryForObject("SELECT revoke_reason FROM videoops_auth_sessions WHERE id=?",String.class,sid(current)));
    }
    @Test void logoutAllRequiresAccessToken() throws Exception {
        Grant g=login();
        logoutAll(null,ORIGIN).andExpect(status().isUnauthorized());
        mvc.perform(post(LOGOUT_ALL).header("Origin",ORIGIN).header("Authorization","Bearer not-a-jwt")
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isUnauthorized());
        // The refresh cookie alone is not enough.
        session(LOGOUT_ALL,g.refresh(),ORIGIN).andExpect(status().isUnauthorized());
        me(g).andExpect(status().isOk());
    }
    @Test void logoutAllRejectsWrongOrMissingOrigin() throws Exception {
        Grant g=login();
        logoutAll(g,"https://wrong.example").andExpect(status().isForbidden());
        logoutAll(g,null).andExpect(status().isForbidden());
        me(g).andExpect(status().isOk());
    }
    @Test void secondLogoutAllWithRevokedTokenIsRejected() throws Exception {
        Grant g=login();
        logoutAll(g,ORIGIN).andExpect(status().isNoContent());
        logoutAll(g,ORIGIN).andExpect(status().isUnauthorized());
    }
    @Test void userCanSignInAgainAfterLogoutAll() throws Exception {
        String sub=subject(),email=email();
        Grant before=login(sub,email);
        logoutAll(before,ORIGIN).andExpect(status().isNoContent());
        Grant after=login(sub,email);
        me(after).andExpect(status().isOk());me(before).andExpect(status().isUnauthorized());
    }
    @Test void logoutAllIsRateLimitedLikeOtherSessionEndpoints() throws Exception {
        Grant g=login();jdbc.update("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            SELECT 'session','127.0.0.1',floor(extract(epoch FROM clock_timestamp())/60)::bigint+n,30
            FROM generate_series(0,1) n ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=30
            """);
        logoutAll(g,ORIGIN).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After","60"));
        me(g).andExpect(status().isOk());
    }
}