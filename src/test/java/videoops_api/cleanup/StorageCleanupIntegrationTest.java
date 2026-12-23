package videoops_api.cleanup;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import videoops_api.workspace.OwnedJobCreationService;
import videoops_api.video.VideoPreset;

import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={"videoops.auth.enabled=true","videoops.ownership.enabled=true","videoops.quota.enabled=true",
    "server.address=127.0.0.1","AWS_S3_BUCKET=videoops-cleanup-test","videoops.cleanup.enabled=false",
    "videoops.recovery.enabled=false","videoops.outbox.dispatcher.enabled=false","videoops.dispatch.manual.enabled=false",
    "videoops.worker.polling.enabled=false","videoops.storage.download.enabled=false","videoops.jobs.query.enabled=false"})
@ActiveProfiles("test")
@Testcontainers
@Import(StorageCleanupIntegrationTest.FakeAws.class)
class StorageCleanupIntegrationTest {
    static final String BUCKET="videoops-cleanup-test";
    @Container static PostgreSQLContainer postgres=new PostgreSQLContainer("postgres:17-alpine");
    @DynamicPropertySource static void properties(DynamicPropertyRegistry r){
        r.add("spring.datasource.url",postgres::getJdbcUrl);r.add("spring.datasource.username",postgres::getUsername);
        r.add("spring.datasource.password",postgres::getPassword);r.add("spring.flyway.url",postgres::getJdbcUrl);
        r.add("spring.flyway.user",postgres::getUsername);r.add("spring.flyway.password",postgres::getPassword);
        r.add("videoops.auth.jwt-secret-base64",()->Base64.getEncoder().encodeToString(new byte[32]));
    }
    @TestConfiguration(proxyBeanMethods=false)
    static class FakeAws {
        @Bean S3Client s3Client(){return mock(S3Client.class);}
        @Bean(destroyMethod="close") S3Presigner s3Presigner(){
            return S3Presigner.builder().region(Region.AP_SOUTH_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test-access-key","test-secret-key"))).build();
        }
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired S3Client s3;
    @Autowired PlatformTransactionManager tx;
    @Autowired OwnedJobCreationService creation;
    UUID owner;
    @BeforeEach void setup() throws Exception {
        try(var c=Objects.requireNonNull(jdbc.getDataSource()).getConnection()){
            assertEquals(postgres.getJdbcUrl().split("\\?",2)[0],c.getMetaData().getURL().split("\\?",2)[0]);
        }
        owner=UUID.randomUUID();
        jdbc.update("INSERT INTO videoops_users(id,email,password_hash) VALUES (?,?,?)",owner,owner+"@example.test","fixture-not-login-hash");
        reset(s3);
        when(s3.getBucketVersioning(any(GetBucketVersioningRequest.class))).thenReturn(GetBucketVersioningResponse.builder().build());
        when(s3.deleteObject(any(DeleteObjectRequest.class))).thenReturn(DeleteObjectResponse.builder().build());
        when(s3.headObject(any(HeadObjectRequest.class))).thenReturn(HeadObjectResponse.builder().contentLength(1024L).contentType("video/mp4").eTag("\"source-etag\"").build());
    }
    String upload(boolean expired){
        String key="uploads/"+UUID.randomUUID()+".mp4";
        jdbc.update("""
            INSERT INTO videoops_uploads(object_key,bucket,owner_id,expected_size_bytes,created_at,upload_url_expires_at)
            VALUES (?,?,?,1024,now()-interval '3 days',now()+(? * interval '1 hour'))
            """,key,BUCKET,owner,expired?-25:1);
        return key;
    }
    StorageCleanupService service(String key,boolean dry){return new StorageCleanupService(jdbc,s3,tx,BUCKET,key,10,24,48,dry);}
    boolean retired(String key){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT retired_at IS NOT NULL FROM videoops_uploads WHERE object_key=?",Boolean.class,key));}
    boolean deleted(String key){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT cleanup_deleted_at IS NOT NULL FROM videoops_uploads WHERE object_key=?",Boolean.class,key));}
    @Test void dryRunDoesNotWriteOrCallAws(){
        String key=upload(true);var result=service(key,true).runOnce();
        assertEquals(1,result.retiredOrEligible());assertFalse(retired(key));verifyNoInteractions(s3);
    }
    @Test void expiredUnusedUploadIsRetiredAndDeleted(){
        String key=upload(true);var result=service(key,false).runOnce();
        assertEquals(1,result.deleted());assertTrue(retired(key));assertTrue(deleted(key));
        verify(s3).deleteObject(argThat((DeleteObjectRequest r)->BUCKET.equals(r.bucket())&&key.equals(r.key())));
        assertEquals(0,service(key,false).runOnce().deleted());
        verify(s3,times(1)).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void unexpiredUploadIsPreserved(){
        String key=upload(false);service(key,false).runOnce();assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void sourceReferencedByPendingJobIsPreserved(){
        String key=upload(true);creation.create(owner,key,VideoPreset.VERTICAL);service(key,false).runOnce();
        assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void gracePeriodProtectsRecentlyExpiredUrl(){
        String key=upload(false);
        jdbc.update("UPDATE videoops_uploads SET upload_url_expires_at=now()-interval '1 hour' WHERE object_key=?",key);
        service(key,false).runOnce();assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void completedJobAndItsSourceArePreserved(){
        String key=upload(true);var job=creation.create(owner,key,VideoPreset.VERTICAL);
        UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,job.id());
        jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
        var claim=new videoops_api.worker.WorkerJobClaimService(jdbc).claim(job.id(),event).orElseThrow();
        String output="outputs/"+job.id()+"/"+claim.claimToken()+"/vertical.mp4";
        assertTrue(new videoops_api.worker.WorkerJobCompletionService(jdbc).complete(job.id(),event,claim.claimToken(),
            new videoops_api.worker.S3UploadedOutput(BUCKET,output,2048L,"\"output-etag\"")));
        service(key,false).runOnce();assertFalse(retired(key));
        assertEquals(output,jdbc.queryForObject("SELECT output_s3_key FROM render_jobs WHERE id=?",String.class,job.id()));
        verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void legacyJobReferenceAlsoProtectsSource(){
        String key=upload(true);var job=creation.create(owner,key,VideoPreset.VERTICAL);
        jdbc.update("UPDATE render_jobs SET owner_id=NULL WHERE id=?",job.id());
        service(key,false).runOnce();assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void retiredUploadCannotBeUsedToCreateJob(){
        String key=upload(true);service(key,false).runOnce();clearInvocations(s3);
        var e=assertThrows(org.springframework.web.server.ResponseStatusException.class,()->creation.create(owner,key,VideoPreset.VERTICAL));
        assertEquals(404,e.getStatusCode().value());verifyNoInteractions(s3);
        assertEquals(0L,jdbc.queryForObject("SELECT count(*) FROM render_jobs WHERE source_s3_key=?",Long.class,key));
    }
    @Test void databaseTriggerBlocksRetiredSourceEvenForDirectSql(){
        String key=upload(true);String active=upload(false);var job=creation.create(owner,active,VideoPreset.VERTICAL);
        service(key,false).runOnce();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->jdbc.update("UPDATE render_jobs SET source_s3_key=? WHERE id=?",key,job.id()));
    }
    @Test void failedDeleteRetainsTombstoneAndRetries(){
        String key=upload(true);
        when(s3.deleteObject(any(DeleteObjectRequest.class))).thenThrow(S3Exception.builder().statusCode(403).message("denied").build());
        assertEquals(1,service(key,false).runOnce().failed());assertTrue(retired(key));assertFalse(deleted(key));
        assertEquals(0,service(key,false).runOnce().failed());
        jdbc.update("UPDATE videoops_uploads SET cleanup_next_attempt_at=now()-interval '1 minute' WHERE object_key=?",key);
        doReturn(DeleteObjectResponse.builder().build()).when(s3).deleteObject(any(DeleteObjectRequest.class));
        assertEquals(1,service(key,false).runOnce().deleted());assertTrue(deleted(key));
    }
    @Test void versionedBucketRefusesActiveCleanup(){
        String key=upload(true);
        when(s3.getBucketVersioning(any(GetBucketVersioningRequest.class))).thenReturn(GetBucketVersioningResponse.builder().status(BucketVersioningStatus.ENABLED).build());
        assertThrows(IllegalStateException.class,()->service(key,false).runOnce());assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void targetKeyDoesNotDeleteOtherUploads(){
        String key=upload(true),other=upload(true);service(key,false).runOnce();assertTrue(deleted(key));assertFalse(retired(other));
        verify(s3,times(1)).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void removesOldRateWindowsButPreservesRecentAndUsage(){
        String key=upload(true),subject=owner.toString();
        long minute=Objects.requireNonNull(jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())/60)::bigint",Long.class));
        jdbc.update("INSERT INTO videoops_rate_windows(scope,subject,window_start,hits) VALUES ('workspace',?,?,1),('workspace',?,?,1)",subject,minute-3000,subject,minute);
        jdbc.update("INSERT INTO videoops_daily_usage(owner_id,usage_day,uploads,upload_bytes) VALUES (?,CURRENT_DATE,1,1024)",owner);
        service(key,false).runOnce();
        assertEquals(1L,jdbc.queryForObject("SELECT count(*) FROM videoops_rate_windows WHERE subject=?",Long.class,subject));
        assertEquals(1024L,jdbc.queryForObject("SELECT upload_bytes FROM videoops_daily_usage WHERE owner_id=?",Long.class,owner));
    }
    @Test void skipsLockedUpload(){
        String key=upload(true);
        new TransactionTemplate(tx).executeWithoutResult(status->{
            jdbc.queryForObject("SELECT object_key FROM videoops_uploads WHERE object_key=? FOR UPDATE",String.class,key);
            try {assertEquals(0,CompletableFuture.supplyAsync(()->service(key,false).runOnce().retiredOrEligible()).get(10,TimeUnit.SECONDS));}
            catch(Exception error){throw new AssertionError(error);}
        });
        assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }

    // ---- A5: old rate windows (IP addresses) are removed even in dry-run or with a versioned bucket ----
    long minute(){return Objects.requireNonNull(jdbc.queryForObject("SELECT floor(extract(epoch FROM clock_timestamp())/60)::bigint",Long.class));}
    void rateWindows(String subject){
        long m=minute();
        jdbc.update("INSERT INTO videoops_rate_windows(scope,subject,window_start,hits) VALUES ('google',?,?,1),('google',?,?,1)",subject,m-3000,subject,m);
    }
    long windows(String subject){return Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) FROM videoops_rate_windows WHERE subject=?",Long.class,subject));}
    @Test void dryRunStillRemovesOldRateWindows(){
        String subject="192.0.2."+(int)(Math.random()*200);rateWindows(subject);
        String key=upload(true);
        var result=service(key,true).runOnce();
        assertTrue(result.dryRun());assertTrue(result.rateWindows()>=1);
        assertEquals(1L,windows(subject));assertFalse(retired(key));verifyNoInteractions(s3);
    }
    @Test void versionedBucketStillRemovesOldRateWindows(){
        String subject="198.51.100."+(int)(Math.random()*200);rateWindows(subject);
        String key=upload(true);
        when(s3.getBucketVersioning(any(GetBucketVersioningRequest.class))).thenReturn(GetBucketVersioningResponse.builder().status(BucketVersioningStatus.ENABLED).build());
        assertThrows(IllegalStateException.class,()->service(key,false).runOnce());
        assertEquals(1L,windows(subject));assertFalse(retired(key));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }

    // ---- A4: automatic deletion of finished jobs after the retention period ----
    @Autowired videoops_api.workspace.OwnedJobDeletionService deletion;
    @Autowired videoops_api.plan.PlanCatalog plans;
    RetentionCleanupService retention(boolean dry){return new RetentionCleanupService(jdbc,deletion,BUCKET,plans,100,dry);}
    UUID finished(String key,String status,int daysAgo){
        var job=creation.create(owner,key,VideoPreset.VERTICAL);
        if("COMPLETED".equals(status)){
            UUID event=jdbc.queryForObject("SELECT id FROM job_outbox WHERE job_id=?",UUID.class,job.id());
            jdbc.update("UPDATE job_outbox SET status='SENT',sent_at=NOW(),locked_until=NULL WHERE id=?",event);
            var claim=new videoops_api.worker.WorkerJobClaimService(jdbc).claim(job.id(),event).orElseThrow();
            assertTrue(new videoops_api.worker.WorkerJobCompletionService(jdbc).complete(job.id(),event,claim.claimToken(),
                new videoops_api.worker.S3UploadedOutput(BUCKET,"outputs/"+job.id()+"/"+claim.claimToken()+"/vertical.mp4",2048L,"\"output-etag\"")));
        } else if(!"PENDING".equals(status)) {
            jdbc.update("UPDATE render_jobs SET status=? WHERE id=?",status,job.id());
        }
        jdbc.update("UPDATE render_jobs SET updated_at=now()-(? * interval '1 day') WHERE id=?",daysAgo,job.id());
        return job.id();
    }
    boolean jobDeleted(UUID id){return Boolean.TRUE.equals(jdbc.queryForObject("SELECT deleted_at IS NOT NULL FROM render_jobs WHERE id=?",Boolean.class,id));}
    java.util.List<String> s3Deletes(){
        var captor=org.mockito.ArgumentCaptor.forClass(DeleteObjectRequest.class);
        verify(s3,atLeast(0)).deleteObject(captor.capture());
        return captor.getAllValues().stream().map(DeleteObjectRequest::key).toList();
    }
    String outputOf(UUID id){return jdbc.queryForObject("SELECT output_s3_key FROM render_jobs WHERE id=?",String.class,id);}
    @Test void retentionDryRunOnlyCounts(){
        UUID a=finished(upload(false),"COMPLETED",8),b=finished(upload(false),"FAILED",8);
        var result=retention(true).runOnce();
        assertTrue(result.dryRun());assertTrue(result.eligible()>=2);assertEquals(0,result.deleted());
        assertFalse(jobDeleted(a));assertFalse(jobDeleted(b));verify(s3,never()).deleteObject(any(DeleteObjectRequest.class));
    }
    @Test void retentionDeletesOnlyOldFinishedJobs(){
        String oldDoneKey=upload(false),oldFailedKey=upload(false),recentKey=upload(false),pendingKey=upload(false);
        UUID oldDone=finished(oldDoneKey,"COMPLETED",8),oldFailed=finished(oldFailedKey,"FAILED",8);
        UUID recent=finished(recentKey,"COMPLETED",6),pending=finished(pendingKey,"PENDING",30);
        String output=outputOf(oldDone);
        var result=retention(false).runOnce();
        assertFalse(result.dryRun());assertTrue(result.deleted()>=2);
        assertTrue(jobDeleted(oldDone));assertTrue(jobDeleted(oldFailed));
        assertFalse(jobDeleted(recent));assertFalse(jobDeleted(pending));
        var keys=s3Deletes();
        assertTrue(keys.containsAll(java.util.List.of(output,oldDoneKey,oldFailedKey)),keys.toString());
        assertFalse(keys.contains(recentKey));assertFalse(keys.contains(pendingKey));assertFalse(keys.contains(outputOf(recent)));
    }
    @Test void retentionDoesNotRefundQuota(){
        UUID id=finished(upload(false),"FAILED",8);
        var before=jdbc.queryForList("SELECT usage_day,jobs,uploads,upload_bytes FROM videoops_daily_usage WHERE owner_id=? ORDER BY usage_day",owner);
        retention(false).runOnce();
        assertTrue(jobDeleted(id));
        assertEquals(before,jdbc.queryForList("SELECT usage_day,jobs,uploads,upload_bytes FROM videoops_daily_usage WHERE owner_id=? ORDER BY usage_day",owner));
    }
    @Test void retentionKeepsSharedSourceUntilItsLastJobGoes(){
        String key=upload(false);
        UUID old=finished(key,"COMPLETED",8),recent=finished(key,"COMPLETED",1);
        retention(false).runOnce();
        assertTrue(jobDeleted(old));assertFalse(jobDeleted(recent));
        assertFalse(s3Deletes().contains(key));assertFalse(retired(key));
    }
    @Test void retentionS3FailureKeepsJobAndRetriesNextRun(){
        UUID id=finished(upload(false),"COMPLETED",8);
        doThrow(software.amazon.awssdk.core.exception.SdkClientException.create("fixture network error"))
            .when(s3).deleteObject(any(DeleteObjectRequest.class));
        assertTrue(retention(false).runOnce().failed()>=1);assertFalse(jobDeleted(id));
        doReturn(DeleteObjectResponse.builder().build()).when(s3).deleteObject(any(DeleteObjectRequest.class));
        retention(false).runOnce();assertTrue(jobDeleted(id));
    }
    @Test void retentionRejectsInvalidSettings(){
        assertThrows(IllegalArgumentException.class,()->new RetentionCleanupService(jdbc,deletion,BUCKET,plans,0,true));
        assertThrows(IllegalArgumentException.class,()->new RetentionCleanupService(jdbc,deletion,BUCKET,plans,101,true));
        assertThrows(IllegalArgumentException.class,()->new RetentionCleanupService(jdbc,deletion," ",plans,10,true));
    }

    @Test void retentionUsesTheOwnersPlan(){
        jdbc.update("UPDATE videoops_users SET plan='PRO' WHERE id=?",owner);   // PRO keeps files for 30 days
        UUID tenDays=finished(upload(false),"COMPLETED",10),fortyDays=finished(upload(false),"FAILED",40);
        retention(false).runOnce();
        assertFalse(jobDeleted(tenDays));assertTrue(jobDeleted(fortyDays));
    }
}