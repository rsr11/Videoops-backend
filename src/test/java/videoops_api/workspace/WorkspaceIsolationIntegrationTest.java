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
import videoops_api.job.CloudJobPersistenceService;
import videoops_api.storage.S3ObjectMetadata;
import videoops_api.video.VideoPreset;
import videoops_api.worker.WorkerJobClaimService;
import videoops_api.worker.WorkerJobCompletionService;
import videoops_api.worker.S3UploadedOutput;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties={"videoops.auth.enabled=true", "videoops.ownership.enabled=true",
    "server.address=127.0.0.1", "AWS_S3_BUCKET=videoops-isolation-test",
    "videoops.outbox.dispatcher.enabled=false", "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false", "videoops.storage.download.enabled=false", "videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(WorkspaceIsolationIntegrationTest.FakeAws.class)
class WorkspaceIsolationIntegrationTest {
    static final String BUCKET="videoops-isolation-test";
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
    @Autowired CloudJobPersistenceService persistence;
    @Autowired OwnedJobCreationService creation;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
    @Autowired WebApplicationContext context;
    @Autowired @Qualifier("springSecurityFilterChain") Filter security;
    MockMvc mvc;
    UUID a,b; String ta,tb;
    @BeforeEach void setup() throws Exception {
        try(var c=java.util.Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            assertEquals(postgres.getJdbcUrl().split("\\?",2)[0],c.getMetaData().getURL().split("\\?",2)[0],"Refusing test outside isolated PostgreSQL");
        }
        // Unique fixtures per test; no destructive cleanup required.
        mvc=MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        a=user();b=user();ta=token(a);tb=token(b);
        reset(s3);
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder()
            .contentLength(1024L).contentType("video/mp4").eTag("\"source-etag\"").build());
    }
    UUID user(){UUID id=UUID.randomUUID();jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",id,id+"@example.test","fixture-not-a-login-hash");return id;}
    String token(UUID id){var now=Instant.now();return "Bearer "+encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(),
        JwtClaimsSet.builder().issuer(AuthSecurityConfig.ISSUER).audience(List.of(AuthSecurityConfig.AUDIENCE))
            .subject(id.toString()).issuedAt(now).expiresAt(now.plusSeconds(900)).id(UUID.randomUUID().toString()).build())).getTokenValue();}
    String upload(String bearer) throws Exception { return upload(bearer,"{\"sizeBytes\":1024}"); }
    String upload(String bearer,String body) throws Exception {
        var result=mvc.perform(post(BASE+"/uploads").header("Authorization",bearer).contentType(MediaType.APPLICATION_JSON)
            .content(body)).andExpect(status().isCreated())
            .andExpect(header().string("Cache-Control","no-store"))
            .andExpect(jsonPath("$.requiredHeaders['if-none-match'][0]").value("*"))
            .andExpect(jsonPath("$.uploadUrl").isString()).andReturn();
        return JsonPath.read(result.getResponse().getContentAsString(),"$.objectKey");
    }
    String jobBody(String key){return "{\"objectKey\":\""+key+"\",\"preset\":\"VERTICAL\"}";}
    UUID job(String bearer,String key) throws Exception {
        var result=mvc.perform(post(BASE+"/jobs").header("Authorization",bearer).contentType(MediaType.APPLICATION_JSON).content(jobBody(key)))
            .andExpect(status().isCreated()).andReturn();
        return UUID.fromString(JsonPath.read(result.getResponse().getContentAsString(),"$.id"));
    }
    UUID complete(String bearer) throws Exception { return complete(bearer,upload(bearer)); }
    UUID complete(String bearer,String key) throws Exception {
        UUID id=job(bearer,key);
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
        jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
        var claim=new WorkerJobClaimService(jdbc).claim(id,event).orElseThrow();
        assertTrue(new WorkerJobCompletionService(jdbc).complete(id,event,claim.claimToken(),
            new S3UploadedOutput(BUCKET,"outputs/"+id+"/"+claim.claimToken()+"/vertical.mp4",2048L,"\"output-etag\"")));
        return id;
    }
    @Test void anonymousWorkspaceAccessIsRejected() throws Exception {
        mvc.perform(get(BASE+"/jobs")).andExpect(status().isUnauthorized());
        mvc.perform(post(BASE+"/uploads").contentType(MediaType.APPLICATION_JSON).content("{\"sizeBytes\":1024}")).andExpect(status().isUnauthorized());
    }
    @Test void uploadRegistersOwnerAndConditionalHeaders() throws Exception {
        String key=upload(ta);
        assertEquals(a,jdbc.queryForObject("SELECT owner_id FROM videoops_uploads WHERE object_key=?",UUID.class,key));
        assertEquals(1024L,jdbc.queryForObject("SELECT expected_size_bytes FROM videoops_uploads WHERE object_key=?",Long.class,key));
        verifyNoInteractions(s3);
    }
    @Test void oversizedUploadIsRejected() throws Exception {
        mvc.perform(post(BASE+"/uploads").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sizeBytes\":104857601}")).andExpect(status().isBadRequest());
    }
    @Test void ownerCanCreateJobAndOutboxAtomically() throws Exception {
        UUID id=job(ta,upload(ta));
        assertEquals(a,jdbc.queryForObject("SELECT owner_id FROM render_jobs WHERE id=?",UUID.class,id));
        assertEquals("PENDING",jdbc.queryForObject("SELECT status FROM job_outbox WHERE job_id=?",String.class,id));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.jobId").value(id.toString())).andExpect(jsonPath("$.dispatchStatus").value("PENDING"));
    }
    @Test void anotherUsersUploadIsRejectedBeforeS3Call() throws Exception {
        String key=upload(ta);
        mvc.perform(post(BASE+"/jobs").header("Authorization",tb).contentType(MediaType.APPLICATION_JSON).content(jobBody(key))).andExpect(status().isNotFound());
        verifyNoInteractions(s3);
    }
    @Test void unregisteredLegacyUploadIsRejected() throws Exception {
        mvc.perform(post(BASE+"/jobs").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON)
            .content(jobBody("uploads/"+UUID.randomUUID()+".mp4"))).andExpect(status().isNotFound());
        verifyNoInteractions(s3);
    }
    @Test void metadataMismatchPreventsJobCreation() throws Exception {
        String key=upload(ta);
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder().contentLength(999L).contentType("video/mp4").eTag("etag").build());
        mvc.perform(post(BASE+"/jobs").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(jobBody(key))).andExpect(status().isConflict());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM render_jobs WHERE source_s3_key=?",Long.class,key));
    }
    @Test void missingS3ObjectPreventsJobCreation() throws Exception {
        String key=upload(ta);
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(404).message("fixture").build());
        mvc.perform(post(BASE+"/jobs").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(jobBody(key))).andExpect(status().isConflict());
    }
    @Test void listAndFilterReturnOnlyOwnersJobs() throws Exception {
        UUID id=job(ta,upload(ta));job(tb,upload(tb));
        mvc.perform(get(BASE+"/jobs?status=PENDING&page=0&size=10").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].jobId").value(id.toString()));
    }
    @Test void otherOwnersJobStatusAndDownloadReturn404() throws Exception {
        UUID id=complete(ta);
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",tb)).andExpect(status().isNotFound());
        mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",tb)).andExpect(status().isNotFound());
    }
    @Test void completedOutputCanBeDownloadedByOwnerOnly() throws Exception {
        UUID id=complete(ta);
        mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sizeBytes").value(2048)).andExpect(jsonPath("$.downloadUrl").isString())
            .andExpect(header().string("Cache-Control","no-store"));
    }
    @Test void pendingOutputCannotBeDownloaded() throws Exception {
        UUID id=job(ta,upload(ta));
        mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",ta)).andExpect(status().isConflict());
    }
    @Test void legacyJobStaysInvisibleAndOldRoutesStayBlocked() throws Exception {
        UUID legacy=persistence.createJobWithOutbox(new S3ObjectMetadata("uploads/"+UUID.randomUUID()+".mp4",1024L,"video/mp4","etag",Instant.now()),VideoPreset.VERTICAL,BUCKET).id();
        mvc.perform(get(BASE+"/jobs/"+legacy).header("Authorization",ta)).andExpect(status().isNotFound());
        mvc.perform(get(BASE+"/jobs").header("Authorization",ta)).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get("/api/v1/jobs/cloud").header("Authorization",ta)).andExpect(status().isForbidden());
        mvc.perform(get("/api/v1/storage/dev/jobs/"+legacy+"/download-url").header("Authorization",ta)).andExpect(status().isForbidden());
    }
    @Test void databaseRejectsCrossOwnerAssignment() throws Exception {
        UUID id=job(ta,upload(ta));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE render_jobs SET owner_id=? WHERE id=?",b,id));
        assertEquals(a,jdbc.queryForObject("SELECT owner_id FROM render_jobs WHERE id=?",UUID.class,id));
    }
    @Test void transactionRollbackRemovesJobAndOutbox() throws Exception {
        String key=upload(ta);
        var id=new java.util.concurrent.atomic.AtomicReference<UUID>();
        new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx -> {
            id.set(creation.create(a,key,VideoPreset.VERTICAL).id());
            tx.setRollbackOnly();
        });
        assertNotNull(id.get());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM render_jobs WHERE id=?",Long.class,id.get()));
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM job_outbox WHERE job_id=?",Long.class,id.get()));
        assertEquals(a,jdbc.queryForObject("SELECT owner_id FROM videoops_uploads WHERE object_key=?",UUID.class,key));
    }

    // ---- Original file names (feature 1) ----
    static String disposition(String downloadUrl) {
        String query=java.net.URI.create(downloadUrl).getRawQuery();
        for(String part:query.split("&")) if(part.startsWith("response-content-disposition="))
            return java.net.URLDecoder.decode(part.substring(part.indexOf('=')+1),java.nio.charset.StandardCharsets.UTF_8);
        throw new AssertionError("No response-content-disposition in presigned URL");
    }
    @Test void fileNameIsSanitizedStoredAndReturnedInListAndGet() throws Exception {
        String key=upload(ta,"{\"sizeBytes\":1024,\"fileName\":\"C:\\\\fakepath\\\\\u00C9t\u00E9 sale\u202E.mp4\"}");
        assertEquals("\u00C9t\u00E9 sale.mp4",jdbc.queryForObject("SELECT original_file_name FROM videoops_uploads WHERE object_key=?",String.class,key));
        UUID id=job(ta,key);
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sourceFileName").value("\u00C9t\u00E9 sale.mp4"));
        mvc.perform(get(BASE+"/jobs").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].jobId").value(id.toString()))
            .andExpect(jsonPath("$.items[0].sourceFileName").value("\u00C9t\u00E9 sale.mp4"));
    }
    @Test void downloadUsesOriginalNameAndPresetWithEncodedHeader() throws Exception {
        UUID id=complete(ta,upload(ta,"{\"sizeBytes\":1024,\"fileName\":\"\u00C9t\u00E9 sale.mp4\"}"));
        var result=mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.fileName").value("\u00C9t\u00E9 sale-vertical.mp4")).andReturn();
        String url=JsonPath.read(result.getResponse().getContentAsString(),"$.downloadUrl");
        assertEquals("attachment; filename=\"Ete sale-vertical.mp4\"; filename*=UTF-8''%C3%89t%C3%A9%20sale-vertical.mp4",disposition(url));
    }
    @Test void uploadsWithoutFileNameKeepDefaultBehaviour() throws Exception {
        UUID id=complete(ta);
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.sourceFileName").value(org.hamcrest.Matchers.nullValue()));
        var result=mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.fileName").value("videoops-"+id+".mp4")).andReturn();
        assertEquals("attachment; filename=\"videoops-"+id+".mp4\"",
            disposition(JsonPath.read(result.getResponse().getContentAsString(),"$.downloadUrl")));
    }
    @Test void unusableFileNameIsStoredAsNull() throws Exception {
        String key=upload(ta,"{\"sizeBytes\":1024,\"fileName\":\"\\u0000 ... \\u202E\"}");
        assertNull(jdbc.queryForObject("SELECT original_file_name FROM videoops_uploads WHERE object_key=?",String.class,key));
    }
    @Test void overlongFileNameIsRejected() throws Exception {
        mvc.perform(post(BASE+"/uploads").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sizeBytes\":1024,\"fileName\":\""+"a".repeat(1025)+"\"}")).andExpect(status().isBadRequest());
        assertEquals(0L,jdbc.queryForObject("SELECT COUNT(*) FROM videoops_uploads WHERE owner_id=?",Long.class,a));
    }
    @Test void anotherUsersFileNameIsNotVisible() throws Exception {
        UUID id=job(ta,upload(ta,"{\"sizeBytes\":1024,\"fileName\":\"private.mp4\"}"));
        mvc.perform(get(BASE+"/jobs").header("Authorization",tb)).andExpect(jsonPath("$.items.length()").value(0));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",tb)).andExpect(status().isNotFound());
    }

    // ---- Delete jobs (feature 4) ----
    org.springframework.test.web.servlet.ResultActions delete(String bearer,UUID id) throws Exception {
        var req=org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(BASE+"/jobs/"+id);
        if(bearer!=null)req.header("Authorization",bearer);
        return mvc.perform(req);
    }
    String sourceKey(UUID id){return jdbc.queryForObject("SELECT source_s3_key FROM render_jobs WHERE id=?",String.class,id);}
    String outputKey(UUID id){return jdbc.queryForObject("SELECT output_s3_key FROM render_jobs WHERE id=?",String.class,id);}
    java.util.List<String> deletedKeys(){
        var captor=org.mockito.ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3,atLeast(0)).deleteObject(captor.capture());
        return captor.getAllValues().stream().peek(r->assertEquals(BUCKET,r.bucket())).map(DeleteObjectRequest::key).toList();
    }
    @Test void deletingCompletedJobRemovesFilesAndHidesIt() throws Exception {
        UUID id=complete(ta);String source=sourceKey(id),output=outputKey(id);
        delete(ta,id).andExpect(status().isNoContent()).andExpect(header().string("Cache-Control","no-store"));
        assertEquals(List.of(output,source),deletedKeys());
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isNotFound());
        mvc.perform(get(BASE+"/jobs/"+id+"/download-url").header("Authorization",ta)).andExpect(status().isNotFound());
        mvc.perform(get(BASE+"/jobs").header("Authorization",ta)).andExpect(jsonPath("$.items.length()").value(0));
        assertNotNull(jdbc.queryForObject("SELECT deleted_at FROM render_jobs WHERE id=?",Object.class,id));
        assertNotNull(jdbc.queryForObject("SELECT retired_at FROM videoops_uploads WHERE object_key=?",Object.class,source));
        assertNotNull(jdbc.queryForObject("SELECT cleanup_deleted_at FROM videoops_uploads WHERE object_key=?",Object.class,source));
    }
    @Test void deletingFailedJobRemovesSourceOnly() throws Exception {
        UUID id=job(ta,upload(ta));String source=sourceKey(id);
        jdbc.update("UPDATE render_jobs SET status='FAILED' WHERE id=?",id);
        delete(ta,id).andExpect(status().isNoContent());
        assertEquals(List.of(source),deletedKeys());
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isNotFound());
    }
    @Test void unfinishedJobsCannotBeDeleted() throws Exception {
        UUID id=job(ta,upload(ta));
        delete(ta,id).andExpect(status().isConflict());
        jdbc.update("UPDATE render_jobs SET status='PROCESSING' WHERE id=?",id);
        delete(ta,id).andExpect(status().isConflict());
        verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk());
        assertNull(jdbc.queryForObject("SELECT retired_at FROM videoops_uploads WHERE object_key=?",Object.class,sourceKey(id)));
    }
    @Test void otherUsersAndUnknownJobsReturn404() throws Exception {
        UUID id=complete(ta);
        delete(tb,id).andExpect(status().isNotFound());
        delete(ta,UUID.randomUUID()).andExpect(status().isNotFound());
        delete(null,id).andExpect(status().isUnauthorized());
        verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk());
    }
    @Test void repeatedDeleteIsSafe() throws Exception {
        UUID id=complete(ta);
        delete(ta,id).andExpect(status().isNoContent());
        delete(ta,id).andExpect(status().isNoContent());
        assertEquals(2,deletedKeys().size());
        delete(tb,id).andExpect(status().isNotFound());
    }
    @Test void sharedSourceIsKeptUntilItsLastJobIsDeleted() throws Exception {
        String key=upload(ta);
        UUID first=complete(ta,key),second=complete(ta,key);
        delete(ta,first).andExpect(status().isNoContent());
        assertEquals(List.of(outputKey(first)),deletedKeys());
        assertNull(jdbc.queryForObject("SELECT retired_at FROM videoops_uploads WHERE object_key=?",Object.class,key));
        mvc.perform(get(BASE+"/jobs/"+second+"/download-url").header("Authorization",ta)).andExpect(status().isOk());
        delete(ta,second).andExpect(status().isNoContent());
        assertEquals(List.of(outputKey(first),outputKey(second),key),deletedKeys());
    }
    @Test void s3FailureKeepsJobVisibleAndRetrySucceeds() throws Exception {
        UUID id=complete(ta);String source=sourceKey(id);
        when(s3.deleteObject(any(DeleteObjectRequest.class)))
            .thenThrow(software.amazon.awssdk.core.exception.SdkClientException.create("fixture network error"));
        delete(ta,id).andExpect(status().isServiceUnavailable());
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk());
        assertNull(jdbc.queryForObject("SELECT deleted_at FROM render_jobs WHERE id=?",Object.class,id));
        assertNull(jdbc.queryForObject("SELECT cleanup_deleted_at FROM videoops_uploads WHERE object_key=?",Object.class,source));
        reset(s3);
        delete(ta,id).andExpect(status().isNoContent());
        assertEquals(List.of(outputKey(id),source),deletedKeys());
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isNotFound());
    }
    @Test void deletedSourceCannotStartANewJob() throws Exception {
        String key=upload(ta);UUID id=complete(ta,key);
        delete(ta,id).andExpect(status().isNoContent());
        mvc.perform(post(BASE+"/jobs").header("Authorization",ta).contentType(MediaType.APPLICATION_JSON).content(jobBody(key)))
            .andExpect(status().isNotFound());
    }
    @Test void databaseRejectsDeletingUnfinishedJob() throws Exception {
        UUID id=job(ta,upload(ta));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            ()->jdbc.update("UPDATE render_jobs SET deleted_at=NOW() WHERE id=?",id));
    }

    // ---- Failure reason (feature 2) ----
    /** Claims the job through the real worker service; returns the claim token. */
    UUID claim(UUID id) {
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
        jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
        jdbc.update("UPDATE render_jobs SET worker_next_attempt_at=NOW() - INTERVAL '1 second' WHERE id=?",id);
        return new WorkerJobClaimService(jdbc).claim(id,event).orElseThrow().claimToken();
    }
    /** Fails the job on its last allowed attempt with the given code and a deliberately "leaky" internal reason. */
    UUID failed(String bearer,videoops_api.job.FailureCode code) throws Exception {
        UUID id=job(bearer,upload(bearer));
        UUID token=claim(id);
        jdbc.update("UPDATE render_jobs SET worker_attempt_count=? WHERE id=?",videoops_api.worker.WorkerProcessingPolicy.MAX_ATTEMPTS,id);
        assertTrue(new WorkerJobClaimService(jdbc).recordFailure(id,token,code,
            "FFmpeg failed: moov atom not found in /tmp/videoops/secret-path/original.mp4"));
        assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM render_jobs WHERE id=?",String.class,id));
        return id;
    }
    @Test void failedJobReturnsSafeCodeAndReasonOnly() throws Exception {
        for(var code:videoops_api.job.FailureCode.values()){
            UUID id=failed(ta,code);
            var result=mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value(code.name()))
                .andExpect(jsonPath("$.failureReason").value(code.message())).andReturn();
            String body=result.getResponse().getContentAsString();
            assertFalse(body.contains("moov")||body.contains("/tmp")||body.contains("FFmpeg"),body);
        }
        mvc.perform(get(BASE+"/jobs?status=FAILED").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.items.length()").value(videoops_api.job.FailureCode.values().length))
            .andExpect(jsonPath("$.items[0].failureCode").isString())
            .andExpect(jsonPath("$.items[0].failureReason").isString());
    }
    @Test void nonFailedJobsHaveNoFailureReason() throws Exception {
        UUID pending=job(ta,upload(ta));
        UUID done=complete(ta);
        for(UUID id:List.of(pending,done)){
            mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
                .andExpect(jsonPath("$.failureCode").value(org.hamcrest.Matchers.nullValue()))
                .andExpect(jsonPath("$.failureReason").value(org.hamcrest.Matchers.nullValue()));
        }
    }
    @Test void retryableFailureIsHiddenUntilFinalAndClearedOnNextClaim() throws Exception {
        UUID id=job(ta,upload(ta));
        UUID token=claim(id);
        assertTrue(new WorkerJobClaimService(jdbc).recordFailure(id,token,videoops_api.job.FailureCode.PROCESSING_ERROR,"temporary"));
        assertEquals("PENDING",jdbc.queryForObject("SELECT status FROM render_jobs WHERE id=?",String.class,id));
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta))
            .andExpect(jsonPath("$.failureCode").value(org.hamcrest.Matchers.nullValue()));
        claim(id);
        assertNull(jdbc.queryForObject("SELECT failure_code FROM render_jobs WHERE id=?",String.class,id));
    }
    @Test void successfulRetryClearsEarlierFailureCode() throws Exception {
        String key=upload(ta);
        UUID id=job(ta,key);
        UUID token=claim(id);
        assertTrue(new WorkerJobClaimService(jdbc).recordFailure(id,token,videoops_api.job.FailureCode.PROCESSING_ERROR,"x"));
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
        UUID second=claim(id);
        assertTrue(new WorkerJobCompletionService(jdbc).complete(id,event,second,
            new S3UploadedOutput(BUCKET,"outputs/"+id+"/"+second+"/vertical.mp4",2048L,"\"output-etag\"")));
        assertNull(jdbc.queryForObject("SELECT failure_code FROM render_jobs WHERE id=?",String.class,id));
    }
    @Test void crashOnLastAttemptIsReportedAsProcessingFailed() throws Exception {
        UUID id=job(ta,upload(ta));
        claim(id);
        jdbc.update("UPDATE render_jobs SET worker_attempt_count=?, worker_lease_until=NOW() - INTERVAL '1 second' WHERE id=?",
            videoops_api.worker.WorkerProcessingPolicy.MAX_ATTEMPTS,id);
        assertTrue(new WorkerJobClaimService(jdbc).failExpiredExhausted()>=1);
        mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.status").value("FAILED"))
            .andExpect(jsonPath("$.failureCode").value("PROCESSING_ERROR"));
    }
    @Test void jobFailedBeforeV17ShowsUnknownAndNoRawError() throws Exception {
        UUID id=job(ta,upload(ta));
        jdbc.update("UPDATE render_jobs SET status='FAILED', error='java.io.IOException: FFmpeg failed at /tmp/secret', failure_code=NULL WHERE id=?",id);
        var result=mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.failureCode").value("UNKNOWN"))
            .andExpect(jsonPath("$.failureReason").value(videoops_api.job.FailureCode.UNKNOWN.message())).andReturn();
        assertFalse(result.getResponse().getContentAsString().contains("/tmp"));
    }
    @Test void databaseRejectsUnknownFailureCode() throws Exception {
        UUID id=job(ta,upload(ta));
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
            ()->jdbc.update("UPDATE render_jobs SET failure_code='RAW_FFMPEG_TEXT' WHERE id=?",id));
    }

    // ---- A3: failures a retry cannot fix fail on the first attempt ----
    @Test void permanentFailuresFailOnTheFirstAttempt() throws Exception {
        for(var code:List.of(videoops_api.job.FailureCode.VIDEO_TOO_LONG,videoops_api.job.FailureCode.UNREADABLE_VIDEO,videoops_api.job.FailureCode.TIMED_OUT)){
            UUID id=job(ta,upload(ta));
            UUID token=claim(id);
            assertTrue(new WorkerJobClaimService(jdbc).recordFailure(id,token,code,"internal detail"));
            assertEquals("FAILED",jdbc.queryForObject("SELECT status FROM render_jobs WHERE id=?",String.class,id));
            assertEquals(1,jdbc.queryForObject("SELECT worker_attempt_count FROM render_jobs WHERE id=?",Integer.class,id));
            mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureCode").value(code.name()));
            UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
            assertTrue(new WorkerJobClaimService(jdbc).claim(id,event).isEmpty(),"a failed job is never claimed again");
        }
    }
    @Test void temporaryFailureIsRetriedWithBackoff() throws Exception {
        UUID id=job(ta,upload(ta));
        UUID token=claim(id);
        assertTrue(new WorkerJobClaimService(jdbc).recordFailure(id,token,videoops_api.job.FailureCode.PROCESSING_ERROR,"S3 timeout"));
        assertEquals("PENDING",jdbc.queryForObject("SELECT status FROM render_jobs WHERE id=?",String.class,id));
        assertTrue(Boolean.TRUE.equals(jdbc.queryForObject("SELECT worker_next_attempt_at > NOW() FROM render_jobs WHERE id=?",Boolean.class,id)));
    }

    // ---- A6: when a finished job's files will be deleted ----
    java.time.OffsetDateTime expiresAt(UUID id) throws Exception {
        var result=mvc.perform(get(BASE+"/jobs/"+id).header("Authorization",ta)).andExpect(status().isOk()).andReturn();
        String value=JsonPath.read(result.getResponse().getContentAsString(),"$.expiresAt");
        return value==null?null:java.time.OffsetDateTime.parse(value);
    }
    @Test void finishedJobsShowWhenTheirFilesWillBeDeleted() throws Exception {
        UUID done=complete(ta);UUID pending=job(ta,upload(ta));
        var finishedAt=jdbc.queryForObject("SELECT updated_at FROM render_jobs WHERE id=?",java.time.OffsetDateTime.class,done);
        assertEquals(finishedAt.plusDays(7).toInstant(),expiresAt(done).toInstant());
        assertNull(expiresAt(pending));
        mvc.perform(get(BASE+"/jobs").header("Authorization",ta)).andExpect(jsonPath("$.items[?(@.jobId=='"+done+"')].expiresAt").isNotEmpty());
        jdbc.update("UPDATE videoops_users SET plan='PRO' WHERE id=?",a);
        assertEquals(finishedAt.plusDays(30).toInstant(),expiresAt(done).toInstant());
    }
}