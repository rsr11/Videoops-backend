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
    "videoops.quota.enabled=true", "videoops.plans.free.daily-jobs=3", "videoops.plans.free.monthly-jobs=4",
    "videoops.plans.free.active-jobs=2", "videoops.quota.daily-uploads=3", "videoops.quota.daily-upload-bytes=2048",
    "videoops.plans.pro.max-upload-bytes=1000",
    "videoops.rate.login-per-minute=3", "videoops.rate.register-per-minute=2", "videoops.rate.workspace-per-minute=60",
    "server.address=127.0.0.1", "AWS_S3_BUCKET=videoops-isolation-test",
    "videoops.outbox.dispatcher.enabled=false", "videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false", "videoops.storage.download.enabled=false", "videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(QuotaIntegrationTest.FakeAws.class)
class QuotaIntegrationTest {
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
    @Autowired videoops_api.quota.DatabaseRateLimiter limiter;
    @Autowired videoops_api.quota.QuotaService quota;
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
    String upload(String bearer) throws Exception {
        var result=mvc.perform(post(BASE+"/uploads").header("Authorization",bearer).contentType(MediaType.APPLICATION_JSON)
            .content("{\"sizeBytes\":1024}")).andExpect(status().isCreated())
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
    UUID complete(String bearer) throws Exception {
        UUID id=job(bearer,upload(bearer));
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,id);
        jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
        var claim=new WorkerJobClaimService(jdbc).claim(id,event).orElseThrow();
        assertTrue(new WorkerJobCompletionService(jdbc).complete(id,event,claim.claimToken(),
            new S3UploadedOutput(BUCKET,"outputs/"+id+"/"+claim.claimToken()+"/vertical.mp4",2048L,"\"output-etag\"")));
        return id;
    }
    int uploadStatus(String bearer, long size) throws Exception {
        return mvc.perform(post(BASE+"/uploads").header("Authorization",bearer)
                .contentType(MediaType.APPLICATION_JSON).content("{\"sizeBytes\":"+size+"}"))
            .andReturn().getResponse().getStatus();
    }
    int jobStatus(String bearer,String key) throws Exception {
        return mvc.perform(post(BASE+"/jobs").header("Authorization",bearer)
                .contentType(MediaType.APPLICATION_JSON).content(jobBody(key)))
            .andReturn().getResponse().getStatus();
    }
    void seed(long jobs,long uploads,long bytes){
        jdbc.update("INSERT INTO videoops_daily_usage(owner_id,usage_day,jobs,uploads,upload_bytes) VALUES (?,(clock_timestamp() AT TIME ZONE 'UTC')::date,?,?,?)",a,jobs,uploads,bytes);
    }
    @Test void tracksUsageAndSeparatesOwners() throws Exception {
        job(ta,upload(ta));
        mvc.perform(get(BASE+"/usage").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.jobsToday").value(1)).andExpect(jsonPath("$.uploadsToday").value(1))
            .andExpect(jsonPath("$.reservedUploadBytesToday").value(1024)).andExpect(jsonPath("$.activeJobs").value(1));
        mvc.perform(get(BASE+"/usage").header("Authorization",tb)).andExpect(status().isOk()).andExpect(jsonPath("$.jobsToday").value(0));
        mvc.perform(get(BASE+"/usage")).andExpect(status().isUnauthorized());
    }
    @Test void reservedBytesLimit() throws Exception {
        upload(ta);upload(ta);assertEquals(429,uploadStatus(ta,1));assertEquals(201,uploadStatus(tb,1024));
    }
    @Test void uploadCountLimit() throws Exception {
        for(int i=0;i<3;i++) assertEquals(201,uploadStatus(ta,1));
        assertEquals(429,uploadStatus(ta,1));
    }
    @Test void activeJobsLimit() throws Exception {
        String key=upload(ta);job(ta,key);job(ta,key);
        assertEquals(429,jobStatus(ta,key));assertEquals(2,quota.usage(a).jobsToday());
    }
    @Test void dailyJobsLimit() throws Exception {
        seed(3,0,0);String key=upload(ta);assertEquals(429,jobStatus(ta,key));verifyNoInteractions(s3);
    }
    @Test void freeUsersCanQueueAWholeDayOfJobsAtOnce() throws Exception {
        // Real default plan table (Free: 5 a day, 5 at once). Nothing finishes in between, like a bulk upload.
        String key=upload(ta); // one video, converted five times
        var policy=new videoops_api.quota.QuotaService(jdbc,
            new videoops_api.plan.PlanCatalog(new org.springframework.mock.env.MockEnvironment()),10,5000,200);
        var tx=new org.springframework.transaction.support.TransactionTemplate(transactions);
        for(int i=0;i<5;i++){
            tx.executeWithoutResult(t->policy.reserveJob(a));
            UUID id=persistence.createJobWithOutbox(new S3ObjectMetadata(key,1024L,
                "video/mp4","etag",Instant.now()),VideoPreset.VERTICAL,BUCKET).id();
            jdbc.update("UPDATE render_jobs SET owner_id=? WHERE id=?",a,id);
        }
        assertEquals(5,policy.usage(a).activeJobs());
        // The sixth is stopped by the daily allowance, not by the queue size.
        var error=assertThrows(videoops_api.api.ApiException.class,()->tx.executeWithoutResult(t->policy.reserveJob(a)));
        assertEquals("DAILY_JOBS",error.code());
    }
    @Test void monthlyJobsLimit() {
        // Independent policy with daily > monthly, so this also works on the first day of a month.
        seed(4,0,0);
        var plans=new videoops_api.plan.PlanCatalog(new org.springframework.mock.env.MockEnvironment()
            .withProperty("videoops.plans.free.daily-jobs","10").withProperty("videoops.plans.free.monthly-jobs","4")
            .withProperty("videoops.plans.free.active-jobs","3"));
        var policy=new videoops_api.quota.QuotaService(jdbc,plans,10,5000,200);
        var error=assertThrows(videoops_api.api.ApiException.class,()->
            new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(tx->policy.reserveJob(a)));
        assertEquals(429,error.getStatusCode().value());assertEquals("MONTHLY_JOBS",error.code());
    }
    @Test void rejectedJobDoesNotConsumeQuota() throws Exception {
        String key=upload(ta);
        when(s3.headObject(any(HeadObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(404).message("fixture").build());
        assertEquals(409,jobStatus(ta,key));assertEquals(0,quota.usage(a).jobsToday());
        assertEquals(0,quota.usage(a).activeJobs());
    }
    @Test void concurrentUploadsCannotOverspend() throws Exception {
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(3)){
            var start=new java.util.concurrent.CountDownLatch(1);
            var calls=new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for(int i=0;i<3;i++) calls.add(pool.submit(()->{start.await();return uploadStatus(ta,1024);}));
            start.countDown();var results=new java.util.ArrayList<Integer>();
            for(var call:calls) results.add(call.get(30,java.util.concurrent.TimeUnit.SECONDS));
            results.sort(Integer::compareTo);assertEquals(List.of(201,201,429),results);
        }
        assertEquals(2048,quota.usage(a).reservedUploadBytesToday());
    }
    void fillRate(String scope,String subject,int hits){
        // Seed the current and next minute to avoid a boundary race in the HTTP tests.
        jdbc.update("""
            INSERT INTO videoops_rate_windows(scope,subject,window_start,hits)
            SELECT ?,?,floor(extract(epoch FROM clock_timestamp())/60)::bigint + n,?
            FROM generate_series(0,1) n
            ON CONFLICT(scope,subject,window_start) DO UPDATE SET hits=EXCLUDED.hits
            """,scope,subject,hits);
    }
    @Test void loginRateLimitBeforePasswordCheck() throws Exception {
        fillRate("login","192.0.2.10",3);
        mvc.perform(post("/api/v1/auth/login").with(r->{r.setRemoteAddr("192.0.2.10");return r;})
            .header("X-Forwarded-For","192.0.2.99").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After","60"));
    }
    @Test void registrationRateLimit() throws Exception {
        fillRate("register","192.0.2.11",2);
        mvc.perform(post("/api/v1/auth/register").with(r->{r.setRemoteAddr("192.0.2.11");return r;})
            .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isTooManyRequests());
    }
    @Test void workspaceRateLimitIsPerUser() throws Exception {
        fillRate("workspace",a.toString(),60);
        mvc.perform(get(BASE+"/usage").header("Authorization",ta)).andExpect(status().isTooManyRequests());
        mvc.perform(get(BASE+"/usage").header("Authorization",tb)).andExpect(status().isOk());
    }
    @Test void completedJobsReleaseActiveSlotsButKeepUsage() throws Exception {
        complete(ta);String key=upload(ta);job(ta,key);job(ta,key);
        assertEquals(3,quota.usage(a).jobsToday());assertEquals(2,quota.usage(a).activeJobs());
    }
    @Test void concurrentJobsCannotExceedActiveLimit() throws Exception {
        String key=upload(ta);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(3)){
            var start=new java.util.concurrent.CountDownLatch(1);
            var calls=new java.util.ArrayList<java.util.concurrent.Future<Integer>>();
            for(int i=0;i<3;i++) calls.add(pool.submit(()->{start.await();return jobStatus(ta,key);}));
            start.countDown();var results=new java.util.ArrayList<Integer>();
            for(var call:calls) results.add(call.get(30,java.util.concurrent.TimeUnit.SECONDS));
            results.sort(Integer::compareTo);assertEquals(List.of(201,201,429),results);
        }
        assertEquals(2,quota.usage(a).jobsToday());assertEquals(2,quota.usage(a).activeJobs());
        assertEquals(2L,jdbc.queryForObject("SELECT count(*) FROM job_outbox o JOIN render_jobs j ON j.id=o.job_id WHERE j.owner_id=?",Long.class,a));
    }
    @Test void rateCounterCannotExceedLimitWithinEachWindow() throws Exception {
        String subject=UUID.randomUUID().toString();
        int accepted=0;
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(4)){
            var calls=new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
            for(int i=0;i<8;i++) calls.add(pool.submit(()->limiter.allow("test",subject,2)));
            for(var call:calls) if(call.get(30,java.util.concurrent.TimeUnit.SECONDS)) accepted++;
        }
        var windows=jdbc.query("SELECT hits FROM videoops_rate_windows WHERE scope='test' AND subject=?",(rs,n)->rs.getInt(1),subject);
        assertFalse(windows.isEmpty());assertTrue(windows.stream().allMatch(h->h<=2));
        assertEquals(accepted,windows.stream().mapToInt(Integer::intValue).sum());
    }

    // ---- Delete jobs (feature 4): quota is never refunded ----
    @Test void deletingJobsDoesNotRefundQuota() throws Exception {
        UUID id=job(ta,upload(ta));
        jdbc.update("UPDATE render_jobs SET status='FAILED' WHERE id=?",id);
        var before=quota.usage(a);
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(BASE+"/jobs/"+id)
            .header("Authorization",ta)).andExpect(status().isNoContent());
        var after=quota.usage(a);
        assertEquals(before.jobsToday(),after.jobsToday());assertEquals(before.jobsThisMonth(),after.jobsThisMonth());
        assertEquals(before.uploadsToday(),after.uploadsToday());assertEquals(before.reservedUploadBytesToday(),after.reservedUploadBytesToday());
    }
    @Test void deletedJobsStillCountTowardsDailyLimit() throws Exception {
        for(int i=0;i<3;i++){
            // Upload limits are tested elsewhere; keep them out of the way so only the job limit applies.
            jdbc.update("UPDATE videoops_daily_usage SET uploads=0,upload_bytes=0 WHERE owner_id=?",a);
            UUID id=job(ta,upload(ta));
            jdbc.update("UPDATE render_jobs SET status='FAILED' WHERE id=?",id);
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(BASE+"/jobs/"+id)
                .header("Authorization",ta)).andExpect(status().isNoContent());
        }
        jdbc.update("UPDATE videoops_daily_usage SET uploads=0,upload_bytes=0 WHERE owner_id=?",a);
        assertEquals(429,jobStatus(ta,upload(ta)));
    }

    // ---- A1/A2/A6: limits by plan, site-wide limits, pause switch, stable error codes ----
    @Autowired videoops_api.plan.JobPlanLookup jobPlans;
    org.springframework.test.web.servlet.ResultActions postJob(String bearer,String key) throws Exception {
        return mvc.perform(post(BASE+"/jobs").header("Authorization",bearer).contentType(MediaType.APPLICATION_JSON).content(jobBody(key)));
    }
    org.springframework.test.web.servlet.ResultActions postUpload(String bearer,long size) throws Exception {
        return mvc.perform(post(BASE+"/uploads").header("Authorization",bearer).contentType(MediaType.APPLICATION_JSON).content("{\"sizeBytes\":"+size+"}"));
    }
    void siteJobsToday(int jobs){
        jdbc.update("""
            INSERT INTO videoops_site_usage(usage_day,jobs) VALUES ((clock_timestamp() AT TIME ZONE 'UTC')::date,?)
            ON CONFLICT(usage_day) DO UPDATE SET jobs=EXCLUDED.jobs
            """,jobs);
    }
    void setPaused(boolean paused){jdbc.update("UPDATE videoops_site_settings SET paused=?,updated_at=now()",paused);}
    @Test void usageShowsThePlanAndItsLimits() throws Exception {
        mvc.perform(get(BASE+"/usage").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.plan").value("FREE")).andExpect(jsonPath("$.dailyJobLimit").value(3))
            .andExpect(jsonPath("$.monthlyJobLimit").value(4)).andExpect(jsonPath("$.activeJobLimit").value(2))
            .andExpect(jsonPath("$.maxVideoSeconds").value(120)).andExpect(jsonPath("$.maxUploadBytes").value(104857600))
            .andExpect(jsonPath("$.retentionDays").value(7)).andExpect(jsonPath("$.paused").value(false))
            .andExpect(jsonPath("$.dailyUploadLimit").value(3)).andExpect(jsonPath("$.jobsToday").value(0));
    }
    @Test void limitsFollowTheUsersPlan() throws Exception {
        String key=upload(ta);   // upload while FREE: this class lowers PRO's upload size limit to 1000 bytes
        jdbc.update("UPDATE videoops_users SET plan='PRO' WHERE id=?",a);
        mvc.perform(get(BASE+"/usage").header("Authorization",ta)).andExpect(status().isOk())
            .andExpect(jsonPath("$.plan").value("PRO")).andExpect(jsonPath("$.dailyJobLimit").value(50))
            .andExpect(jsonPath("$.maxVideoSeconds").value(300)).andExpect(jsonPath("$.retentionDays").value(30));
        jdbc.update("UPDATE videoops_daily_usage SET jobs=3 WHERE owner_id=?",a);   // the upload created today's row
        postJob(ta,key).andExpect(status().isCreated());   // a FREE user would be at the daily limit of 3
        assertEquals(300,jobPlans.limitsForJob(jdbc.queryForObject("SELECT id FROM render_jobs WHERE owner_id=?",UUID.class,a)).maxVideoSeconds());
    }
    @Test void dailyJobLimitHasCode() throws Exception {
        seed(3,0,0);
        postJob(ta,upload(ta)).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("DAILY_JOBS"))
            .andExpect(jsonPath("$.message").isString()).andExpect(header().string("Cache-Control","no-store"));
    }
    @Test void activeJobLimitHasCode() throws Exception {
        String key=upload(ta);job(ta,key);job(ta,key);
        postJob(ta,key).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("ACTIVE_JOBS"));
    }
    @Test void dailyUploadLimitHasCode() throws Exception {
        for(int i=0;i<3;i++) postUpload(ta,1).andExpect(status().isCreated());
        postUpload(ta,1).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("DAILY_UPLOADS"));
        upload(tb);upload(tb);   // 2 x 1024 bytes = the daily byte limit
        postUpload(tb,1).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("DAILY_UPLOADS"));
    }
    @Test void uploadLargerThanThePlanAllowsIsRefused() throws Exception {
        jdbc.update("UPDATE videoops_users SET plan='PRO' WHERE id=?",a);   // pro max-upload-bytes=1000 in this test
        postUpload(ta,1024).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("UPLOAD_TOO_LARGE"));
        postUpload(ta,1000).andExpect(status().isCreated());
    }
    @Test void siteDailyLimitStopsEveryoneAndChangesNoCounters() throws Exception {
        String ka=upload(ta),kb=upload(tb);
        siteJobsToday(200);
        try {
            postJob(ta,ka).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("SITE_BUSY"));
            postJob(tb,kb).andExpect(status().isTooManyRequests()).andExpect(jsonPath("$.code").value("SITE_BUSY"));
            assertEquals(0,quota.usage(a).jobsToday());assertEquals(0,quota.usage(a).activeJobs());
        } finally { jdbc.update("DELETE FROM videoops_site_usage"); }
    }
    @Test void siteLimitHoldsForConcurrentRequests() throws Exception {
        String ka=upload(ta),kb=upload(tb);
        siteJobsToday(199);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var start=new java.util.concurrent.CountDownLatch(1);
            var first=pool.submit(()->{start.await();return jobStatus(ta,ka);});
            var second=pool.submit(()->{start.await();return jobStatus(tb,kb);});
            start.countDown();
            var results=new java.util.ArrayList<>(List.of(first.get(30,java.util.concurrent.TimeUnit.SECONDS),second.get(30,java.util.concurrent.TimeUnit.SECONDS)));
            results.sort(Integer::compareTo);assertEquals(List.of(201,429),results);
            assertEquals(200,jdbc.queryForObject("SELECT jobs FROM videoops_site_usage",Integer.class));
        } finally { jdbc.update("DELETE FROM videoops_site_usage"); }
    }
    @Test void jobsCountTowardsTheSiteTotal() throws Exception {
        jdbc.update("DELETE FROM videoops_site_usage");
        job(ta,upload(ta));job(tb,upload(tb));
        assertEquals(2,jdbc.queryForObject("SELECT jobs FROM videoops_site_usage",Integer.class));
        jdbc.update("DELETE FROM videoops_site_usage");
    }
    @Test void pauseStopsNewWorkButNotReadingOrDeleting() throws Exception {
        UUID finished=job(ta,upload(ta));
        jdbc.update("UPDATE render_jobs SET status='FAILED' WHERE id=?",finished);
        long uploads=quota.usage(a).uploadsToday();
        setPaused(true);
        try {
            postUpload(ta,1).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("PAUSED"));
            String key=jdbc.queryForObject("SELECT source_s3_key FROM render_jobs WHERE id=?",String.class,finished);
            postJob(ta,key).andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("PAUSED"));
            mvc.perform(get(BASE+"/usage").header("Authorization",ta)).andExpect(status().isOk()).andExpect(jsonPath("$.paused").value(true));
            mvc.perform(get(BASE+"/jobs").header("Authorization",ta)).andExpect(status().isOk());
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(BASE+"/jobs/"+finished)
                .header("Authorization",ta)).andExpect(status().isNoContent());
            assertEquals(uploads,quota.usage(a).uploadsToday());
        } finally { setPaused(false); }
        postUpload(ta,1).andExpect(status().isCreated());
    }
}