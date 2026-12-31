package videoops_api.workspace;

import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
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
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import videoops_api.config.AuthSecurityConfig;
import videoops_api.worker.WorkerJobClaimService;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** The crop position from the API request to the worker, against a real PostgreSQL. */
@SpringBootTest(properties={"videoops.auth.enabled=true", "videoops.ownership.enabled=true",
    "server.address=127.0.0.1", "AWS_S3_BUCKET=videoops-crop-test",
    "videoops.outbox.dispatcher.enabled=false", "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false", "videoops.storage.download.enabled=false", "videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(CropPositionIntegrationTest.FakeAws.class)
class CropPositionIntegrationTest {
    static final String BUCKET="videoops-crop-test";
    static final String BASE="/api/v1/workspace";
    @Container static PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    static final String SECRET=secret();
    static String secret(){byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);return Base64.getEncoder().encodeToString(bytes);}
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username",postgres::getUsername);
        r.add("spring.datasource.password",postgres::getPassword);r.add("spring.flyway.url",postgres::getJdbcUrl);
        r.add("spring.flyway.user",postgres::getUsername);r.add("spring.flyway.password",postgres::getPassword);
        r.add("videoops.auth.jwt-secret-base64",()->SECRET);
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class FakeAws {
        @Bean S3Client s3Client(){return mock(S3Client.class);}
        @Bean(destroyMethod="close") S3Presigner s3Presigner(){
            return S3Presigner.builder().region(Region.AP_SOUTH_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-access-key","test-secret-key")))
                .build();
        }
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired S3Client s3;
    @Autowired JwtEncoder encoder;
    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    MockMvc mvc;
    String token;
    @BeforeEach void setup() throws Exception {
        try(var c=java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            assertEquals(postgres.getJdbcUrl().split("\\?",2)[0],c.getMetaData().getURL().split("\\?",2)[0],"Refusing test outside isolated PostgreSQL");
        }
        // Unique fixtures per test; no destructive cleanup required.
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        token=token(user());
        reset(s3);
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
            .contentLength(1024L).contentType("video/mp4").eTag("\"source-etag\"").build());
    }
    UUID user(){UUID id=UUID.randomUUID();jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",id,id+"@example.test","fixture-not-a-login-hash");return id;}
    String token(UUID id){var now=Instant.now();return "Bearer "+encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
        JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE))
            .subject(id.toString()).issuedAt(now).expiresAt(now.plusSeconds(900)).id(UUID.randomUUID().toString()).build())).getTokenValue();}
    org.springframework.test.web.servlet.ResultActions create(String extraJson) throws Exception {
        var upload=mvc.perform(post(BASE+"/uploads").header("Authorization",token).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sizeBytes\":1024}")).andExpect(status().isCreated()).andReturn();
        String key=JsonPath.read(upload.getResponse().getContentAsString(),"$.objectKey");
        return mvc.perform(post(BASE+"/jobs").header("Authorization",token).contentType(MediaType.APPLICATION_JSON)
            .content("{\"objectKey\":\""+key+"\",\"preset\":\"VERTICAL\""+extraJson+"}"));
    }
    /** Creates a job, checks what the API reports, then claims it as the worker does. */
    int positionTheWorkerGets(String extraJson,int expected) throws Exception {
        var created=create(extraJson).andExpect(status().isCreated()).andReturn();
        UUID id=UUID.fromString(JsonPath.read(created.getResponse().getContentAsString(),"$.id"));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",token)).andExpect(status().isOk())
            .andExpect(jsonPath("$.cropPosition").value(expected));
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
        jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
        return new WorkerJobClaimService(jdbc).claim(id,event).orElseThrow().cropPosition();
    }
    @Test void chosenPositionReachesTheWorker() throws Exception {
        for(int position:new int[]{0,20,100})
            assertEquals(position,positionTheWorkerGets(",\"cropPosition\":"+position,position));
    }
    @Test void requestsWithoutAPositionKeepTheCentre() throws Exception {
        assertEquals(50,positionTheWorkerGets("",50));
        assertEquals(50,positionTheWorkerGets(",\"cropPosition\":null",50));
    }
    @Test void positionsOutsideTheRangeAreRefusedAndCreateNoJob() throws Exception {
        int before=jdbc.queryForObject("SELECT count(*) FROM render_jobs",Integer.class);
        for(String bad:List.of("-1","101","\"left\"")) create(",\"cropPosition\":"+bad).andExpect(status().isBadRequest());
        assertEquals(before,jdbc.queryForObject("SELECT count(*) FROM render_jobs",Integer.class));
        var refused=assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            ()->jdbc.update("INSERT INTO render_jobs(id,preset,status,created_at,updated_at,crop_position) VALUES (?,'VERTICAL','PENDING',now(),now(),101)",UUID.randomUUID()));
        assertTrue(refused.getMessage().contains("render_jobs_crop_position_range"),refused.getMessage());
    }
}