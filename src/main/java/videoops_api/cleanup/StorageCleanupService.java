package videoops_api.cleanup;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningRequest;

import java.util.Objects;

public class StorageCleanupService {
    private static final Logger log = LoggerFactory.getLogger(StorageCleanupService.class);
    private static final String KEY_PATTERN = "uploads/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.mp4";
    private static final String UNUSED = """
        NOT EXISTS (SELECT 1 FROM render_jobs j
                    WHERE j.source_bucket=u.bucket AND j.source_s3_key=u.object_key)
        """;
    private final JdbcTemplate jdbc;
    private final S3Client s3;
    private final TransactionTemplate tx;
    private final String bucket, onlyKey;
    private final int batch, graceHours, rateHours;
    private final boolean dryRun;

    public StorageCleanupService(JdbcTemplate jdbc, S3Client s3, PlatformTransactionManager manager,
            String bucket, String onlyKey, int batch, int graceHours, int rateHours, boolean dryRun) {
        this.jdbc=jdbc; this.s3=s3; this.bucket=Objects.requireNonNull(bucket);
        this.onlyKey=Objects.requireNonNull(onlyKey); this.batch=batch; this.graceHours=graceHours;
        this.rateHours=rateHours; this.dryRun=dryRun;
        if(bucket.isBlank() || (!onlyKey.isEmpty() && !onlyKey.matches(KEY_PATTERN)) || batch<1 || batch>100
                || graceHours<24 || graceHours>8760 || rateHours<24 || rateHours>8760)
            throw new IllegalArgumentException("Invalid cleanup configuration");
        tx=new TransactionTemplate(manager);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public Result runOnce() {
        // Old rate windows hold IP addresses (the Privacy page promises about 48 hours). Removing them
        // touches no S3 object, so it runs first: in dry-run mode too, and even if the bucket check fails.
        int old=pruneRateWindows();
        if(dryRun) {
            long eligible = jdbc.queryForObject("""
                SELECT count(*) FROM videoops_uploads u WHERE bucket=? AND (?='' OR object_key=?)
                AND retired_at IS NULL AND upload_url_expires_at < clock_timestamp() - (? * interval '1 hour') AND
                """ + UNUSED, Long.class,bucket,onlyKey,onlyKey,graceHours);
            long retry = jdbc.queryForObject("""
                SELECT count(*) FROM videoops_uploads u WHERE bucket=? AND (?='' OR object_key=?)
                AND retired_at IS NOT NULL AND cleanup_deleted_at IS NULL
                AND cleanup_next_attempt_at<=clock_timestamp() AND
                """ + UNUSED,Long.class,bucket,onlyKey,onlyKey);
            log.info("Cleanup dry run: eligible uploads={}, retryable deletions={}, rate windows removed={}",eligible,retry,old);
            return new Result(eligible,retry,0,0,old,true);
        }
        // Refuse versioned/suspended buckets: a simple DeleteObject would not necessarily reclaim storage.
        var versioning=s3.getBucketVersioning(GetBucketVersioningRequest.builder().bucket(bucket)
            .overrideConfiguration(c -> c.apiCallTimeout(java.time.Duration.ofSeconds(20))
                .apiCallAttemptTimeout(java.time.Duration.ofSeconds(8))).build());
        if(versioning.statusAsString()!=null && !versioning.statusAsString().isBlank())
            throw new IllegalStateException("Cleanup requires a never-versioned development bucket");
        int retired=0, deleted=0, failed=0;
        for(int i=0;i<batch;i++) {
            Boolean result=tx.execute(status -> retireOne());
            if(!Boolean.TRUE.equals(result)) break;
            retired++;
        }
        for(int i=0;i<batch;i++) {
            Outcome outcome=tx.execute(status -> deleteOne());
            if(outcome==null || outcome==Outcome.NONE) break;
            if(outcome==Outcome.DELETED) deleted++; else failed++;
        }
        log.info("Cleanup completed: retired={}, deleted={}, retry scheduled={}, rate windows removed={}",retired,deleted,failed,old);
        return new Result(retired,0,deleted,failed,old,false);
    }

    private int pruneRateWindows() {
        return jdbc.update("""
            DELETE FROM videoops_rate_windows WHERE (scope,subject,window_start) IN (
                SELECT scope,subject,window_start FROM videoops_rate_windows
                WHERE window_start < floor(extract(epoch FROM clock_timestamp())/60)::bigint - (? * 60)
                ORDER BY window_start LIMIT ? FOR UPDATE SKIP LOCKED)
            """,rateHours,batch*100);
    }

    private boolean retireOne() {
        var keys=jdbc.query("""
            SELECT object_key FROM videoops_uploads u WHERE bucket=? AND (?='' OR object_key=?)
            AND retired_at IS NULL AND upload_url_expires_at < clock_timestamp() - (? * interval '1 hour') AND
            """ + UNUSED + " ORDER BY upload_url_expires_at, object_key LIMIT 1 FOR UPDATE OF u SKIP LOCKED",
            (rs,n)->rs.getString(1),bucket,onlyKey,onlyKey,graceHours);
        if(keys.isEmpty()) return false;
        // Recheck in a fresh READ COMMITTED statement after locking; a concurrent job may have committed.
        return jdbc.update("""
            UPDATE videoops_uploads u SET retired_at=clock_timestamp(),cleanup_next_attempt_at=clock_timestamp()
            WHERE bucket=? AND object_key=? AND retired_at IS NULL AND
            """ + UNUSED,bucket,keys.getFirst())==1;
    }
    private Outcome deleteOne() {
        var keys=jdbc.query("""
            SELECT object_key FROM videoops_uploads u WHERE bucket=? AND (?='' OR object_key=?)
            AND retired_at IS NOT NULL AND cleanup_deleted_at IS NULL AND cleanup_next_attempt_at<=clock_timestamp()
            AND
            """ + UNUSED + " ORDER BY cleanup_next_attempt_at, object_key LIMIT 1 FOR UPDATE OF u SKIP LOCKED",
            (rs,n)->rs.getString(1),bucket,onlyKey,onlyKey);
        if(keys.isEmpty()) return Outcome.NONE;
        String key=keys.getFirst();
        if(!key.matches(KEY_PATTERN)) throw new IllegalStateException("Invalid cleanup object key");
        // Retirement is already committed. The tombstone is retained permanently and the trigger blocks new references.
        Boolean referenced=jdbc.queryForObject("SELECT EXISTS(SELECT 1 FROM render_jobs WHERE source_bucket=? AND source_s3_key=?)",Boolean.class,bucket,key);
        if(Boolean.TRUE.equals(referenced)) return Outcome.NONE;
        try {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key)
                .overrideConfiguration(c -> c.apiCallTimeout(java.time.Duration.ofSeconds(20))
                    .apiCallAttemptTimeout(java.time.Duration.ofSeconds(8))).build());
        } catch (software.amazon.awssdk.core.exception.SdkException error) {
            jdbc.update("UPDATE videoops_uploads SET cleanup_next_attempt_at=clock_timestamp()+interval '15 minutes' WHERE object_key=?",key);
            log.warn("S3 cleanup failed; retry scheduled (exception type={})",error.getClass().getSimpleName());
            return Outcome.RETRY;
        }
        jdbc.update("UPDATE videoops_uploads SET cleanup_deleted_at=clock_timestamp(),cleanup_next_attempt_at=NULL WHERE object_key=?",key);
        return Outcome.DELETED;
    }
    private enum Outcome { NONE, DELETED, RETRY }
    public record Result(long retiredOrEligible,long pendingRetries,long deleted,long failed,long rateWindows,boolean dryRun) {}
}