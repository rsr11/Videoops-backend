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

@SpringBootTest(properties={"videoops.auth.enabled=true", "videoops.auth.google.enabled=true",
    "videoops.auth.google.client-id=local-test.apps.googleusercontent.com", "videoops.ownership.enabled=true",
    "videoops.quota.enabled=true", "videoops.rate.google-per-minute=10", "server.address=127.0.0.1",
    "AWS_S3_BUCKET=videoops-isolation-test", "videoops.cleanup.enabled=false",
    "videoops.outbox.dispatcher.enabled=false", "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false", "videoops.storage.download.enabled=false", "videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(GoogleAuthIntegrationTest.Fakes.class)
class GoogleAuthIntegrationTest {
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
        jdbc.update("DELETE FROM videoops_rate_windows WHERE scope='google' AND subject='127.0.0.1'");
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
    String login(String sub,String email) throws Exception {
        var c=challenge();return JsonPath.read(submit(c,token(c,sub,email)).andExpect(status().isOk())
            .andExpect(jsonPath("$.expiresIn").value(900)).andReturn().getResponse().getContentAsString(),"$.accessToken");
    }
    String me(String token) throws Exception {
        return JsonPath.read(mvc.perform(get("/api/v1/auth/me").header("Authorization","Bearer "+token))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),"$.userId");
    }
    @Test void googleCreatesVerifiedAccountAndWorkspaceToken() throws Exception {
        String sub=subject(),email=email(),t=login(sub,email),id=me(t);
        var row=jdbc.queryForMap("SELECT auth_provider,password_hash,email_verified_at,google_sub FROM videoops_users WHERE id=?",UUID.fromString(id));
        assertEquals("GOOGLE",row.get("auth_provider"));assertNull(row.get("password_hash"));assertNotNull(row.get("email_verified_at"));assertEquals(sub,row.get("google_sub"));
        mvc.perform(get("/api/v1/workspace/usage").header("Authorization","Bearer "+t)).andExpect(status().isOk());
    }
    @Test void repeatedSignInPreservesUuid() throws Exception {String sub=subject(),email=email();assertEquals(me(login(sub,email)),me(login(sub,email)));}
    @Test void distinctAccountsHaveDistinctUuids() throws Exception {assertNotEquals(me(login(subject(),email())),me(login(subject(),email())));}
    @Test void localEmailCollisionDoesNotLink() throws Exception {
        String email=email(),sub=subject();UUID id=UUID.randomUUID();
        jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",id,email,"test-fixture");
        var c=challenge();submit(c,token(c,sub,email)).andExpect(status().isConflict());
        assertEquals("LOCAL",jdbc.queryForObject("SELECT auth_provider FROM videoops_users WHERE id=?",String.class,id));
        assertNull(jdbc.queryForObject("SELECT google_sub FROM videoops_users WHERE id=?",String.class,id));
    }
    @Test void secondGoogleSubjectWithSameEmailRejected() throws Exception {String email=email();login(subject(),email);var c=challenge();submit(c,token(c,subject(),email)).andExpect(status().isConflict());}
    @Test void unverifiedEmailRejected() throws Exception {var c=challenge();submit(c,signed(GOOGLE,c.nonce(),subject(),email(),false,CLIENT,"https://accounts.google.com",Instant.now().plusSeconds(300))).andExpect(status().isUnauthorized());}
    @Test void thirdPartyEmailRejected() throws Exception {var c=challenge();submit(c,token(c,subject(),"test@example.org")).andExpect(status().isUnauthorized());}
    @Test void wrongSignatureRejected() throws Exception {var c=challenge();submit(c,signed(OTHER,c.nonce(),subject(),email(),true,CLIENT,"https://accounts.google.com",Instant.now().plusSeconds(300))).andExpect(status().isUnauthorized());}
    @Test void wrongAudienceRejected() throws Exception {var c=challenge();submit(c,signed(GOOGLE,c.nonce(),subject(),email(),true,"wrong-client","https://accounts.google.com",Instant.now().plusSeconds(300))).andExpect(status().isUnauthorized());}
    @Test void wrongIssuerRejected() throws Exception {var c=challenge();submit(c,signed(GOOGLE,c.nonce(),subject(),email(),true,CLIENT,"https://wrong.example",Instant.now().plusSeconds(300))).andExpect(status().isUnauthorized());}
    @Test void expiredIdTokenRejected() throws Exception {var c=challenge();submit(c,signed(GOOGLE,c.nonce(),subject(),email(),true,CLIENT,"https://accounts.google.com",Instant.now().minusSeconds(10))).andExpect(status().isUnauthorized());}
    @Test void mismatchedNonceRejected() throws Exception {var c=challenge();submit(c,signed(GOOGLE,"wrong-nonce",subject(),email(),true,CLIENT,"https://accounts.google.com",Instant.now().plusSeconds(300))).andExpect(status().isUnauthorized());}
    @Test void replayRejected() throws Exception {var c=challenge();String t=token(c,subject(),email());submit(c,t).andExpect(status().isOk());submit(c,t).andExpect(status().isUnauthorized());}
    @Test void incorrectBrowserCookieRejected() throws Exception {var c=challenge();String t=token(c,subject(),email());submit(new Challenge(c.nonce(),new Cookie("videoops_google_nonce","A".repeat(43))),t).andExpect(status().isUnauthorized());}
    @Test void expiredChallengeRejected() throws Exception {var c=challenge();jdbc.update("UPDATE videoops_google_challenges SET expires_at=NOW()-INTERVAL '1 second'");submit(c,token(c,subject(),email())).andExpect(status().isUnauthorized());}
    @Test void crossOriginChallengeRejected() throws Exception {mvc.perform(post(PATH+"/challenge").header("Origin","https://wrong.example").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());}
    @Test void localPasswordEndpointsBlocked() throws Exception {
        String t=login(subject(),email());
        for(String path:List.of("/api/v1/auth/register","/api/v1/auth/login")){
            mvc.perform(post(path).header("Authorization","Bearer "+t).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isForbidden());
        }
    }
    @Test void legacyTokenRejected() throws Exception {
        UUID id=UUID.randomUUID();jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",id,email(),"fixture");
        Instant now=Instant.now();String t=encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
            JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE)).subject(id.toString()).issuedAt(now).expiresAt(now.plusSeconds(900)).build())).getTokenValue();
        mvc.perform(get("/api/v1/auth/me").header("Authorization","Bearer "+t)).andExpect(status().isUnauthorized());
    }
    @Test void googleTokenIsNotWorkspaceBearerToken() throws Exception {var c=challenge();mvc.perform(get("/api/v1/auth/me").header("Authorization","Bearer "+token(c,subject(),email()))).andExpect(status().isUnauthorized());}
    @Test void signInRateLimitApplied() throws Exception {
        // Seed this and next fixed window to avoid a minute-boundary race.
        jdbc.update("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            SELECT 'google','127.0.0.1',floor(extract(epoch FROM clock_timestamp())/60)::bigint+n,10
            FROM generate_series(0,1) n ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=10
            """);
        mvc.perform(post(PATH+"/challenge").header("Origin",ORIGIN).contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After","60"));
    }

    // ---- A2: new sign-ups stop at videoops.site.max-users (default 100); existing users still sign in ----
    List<UUID> fillUsersTo(long target){
        long count=jdbc.queryForObject("SELECT count(*) FROM videoops_users",Long.class);
        if(count>=target) return List.of();
        return jdbc.queryForList("""
            INSERT INTO videoops_users(id,email,password_hash)
            SELECT gen_random_uuid(), gen_random_uuid()||'@fixture.test','fixture-not-a-login-hash' FROM generate_series(1,?)
            RETURNING id
            """,UUID.class,target-count);
    }
    void removeUsers(List<UUID> ids){for(UUID id:ids) jdbc.update("DELETE FROM videoops_users WHERE id=?",id);}
    long users(){return jdbc.queryForObject("SELECT count(*) FROM videoops_users",Long.class);}
    @Test void newSignupIsRefusedAtTheUserLimitButExistingUsersSignIn() throws Exception {
        String sub=subject(),email=email();
        String before=me(login(sub,email));
        var fixtures=fillUsersTo(100);
        try {
            var c=challenge();
            submit(c,token(c,subject(),email())).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("SIGNUPS_CLOSED")).andExpect(jsonPath("$.message").isString());
            assertEquals(100,users());
            assertEquals(before,me(login(sub,email)));   // an existing user still signs in
        } finally { removeUsers(fixtures); }
    }
    @Test void concurrentSignupsCannotPassTheUserLimit() throws Exception {
        var c1=challenge();var c2=challenge();
        String t1=token(c1,subject(),email()),t2=token(c2,subject(),email());
        var fixtures=fillUsersTo(99);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var start=new java.util.concurrent.CountDownLatch(1);
            var a=pool.submit(()->{start.await();return submit(c1,t1).andReturn().getResponse().getStatus();});
            var b=pool.submit(()->{start.await();return submit(c2,t2).andReturn().getResponse().getStatus();});
            start.countDown();
            var results=new java.util.ArrayList<>(List.of(a.get(30,java.util.concurrent.TimeUnit.SECONDS),b.get(30,java.util.concurrent.TimeUnit.SECONDS)));
            results.sort(Integer::compareTo);assertEquals(List.of(200,403),results);
            assertEquals(100,users());
        } finally { removeUsers(fixtures); }
    }
}