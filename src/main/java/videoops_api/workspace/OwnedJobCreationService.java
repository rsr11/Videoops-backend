package videoops_api.workspace;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.ObjectProvider;
import videoops_api.quota.QuotaService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import videoops_api.job.CloudJobPersistenceService;
import videoops_api.job.ImmediateOutboxDispatcher;
import videoops_api.job.VideoJob;
import videoops_api.video.CropPosition;
import videoops_api.video.VideoPreset;
import java.util.UUID;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = {"videoops.auth.enabled", "videoops.ownership.enabled"}, havingValue = "true")
public class OwnedJobCreationService {
    private final OwnedStorageService storage;
    private final CloudJobPersistenceService persistence;
    @PersistenceContext
    private EntityManager em;
    private final JdbcTemplate jdbc;
    private final String bucket;
    private final ObjectProvider<QuotaService> quota;
    private final ObjectProvider<ImmediateOutboxDispatcher> immediate;

    public OwnedJobCreationService(OwnedStorageService storage, CloudJobPersistenceService persistence,
            JdbcTemplate jdbc, @Value("${AWS_S3_BUCKET}") String bucket, ObjectProvider<QuotaService> quota,
            ObjectProvider<ImmediateOutboxDispatcher> immediate) {
        this.storage = storage; this.persistence = persistence; this.jdbc = jdbc; this.bucket = bucket; this.quota = quota;
        this.immediate = immediate;
    }

    // The existing persistence service must join this transaction (default REQUIRED propagation).
    // Job + outbox + owner either commit together or roll back together.
    @Transactional
    public VideoJob create(UUID owner, String objectKey, VideoPreset preset) {
        return create(owner, objectKey, preset, CropPosition.CENTER);
    }

    /** cropPosition: which part of the frame to keep, 0-100 (see CropPosition). */
    @Transactional
    public VideoJob create(UUID owner, String objectKey, VideoPreset preset, int cropPosition) {
        CropPosition.require(cropPosition);
        quota.ifAvailable(q -> q.reserveJob(owner));
        var source = storage.verifiedSource(owner, objectKey);
        VideoJob job = persistence.createJobWithOutbox(source, preset, bucket);
        em.flush();
        int updated = jdbc.update("""
            UPDATE render_jobs SET owner_id=?, crop_position=?
            WHERE id=? AND owner_id IS NULL AND source_bucket=? AND source_s3_key=?
            """, owner,cropPosition,job.id(),bucket,objectKey);
        if (updated != 1) throw new IllegalStateException("Could not assign job ownership");
        // The legacy JPA entity has no owner or crop position field. Detach flushed state after the JDBC write.
        em.clear();
        // Send to SQS once this transaction commits (only where the outbox dispatcher runs).
        immediate.ifAvailable(dispatcher -> dispatcher.dispatchAfterCommit(job.id()));
        return job;
    }
}