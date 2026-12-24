package videoops_api.cleanup;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.services.s3.S3Client;
import videoops_api.plan.PlanCatalog;
import videoops_api.workspace.OwnedJobDeletionService;

@Configuration(proxyBeanMethods=false)
@Profile("(local | prod) & !worker")
@ConditionalOnProperty(name="videoops.cleanup.enabled",havingValue="true")
@EnableScheduling
public class CleanupConfig {
    @Bean StorageCleanupService storageCleanupService(JdbcTemplate jdbc,S3Client s3,PlatformTransactionManager tx,
            @Value("${AWS_S3_BUCKET}") String bucket,
            @Value("${videoops.cleanup.only-key:}") String onlyKey,
            @Value("${videoops.cleanup.batch-size:20}") int batch,
            @Value("${videoops.cleanup.grace-hours:24}") int grace,
            @Value("${videoops.cleanup.rate-retention-hours:48}") int rate,
            @Value("${videoops.cleanup.dry-run:true}") boolean dryRun,
            @Value("${server.address:}") String address,
            @Value("${videoops.deployment.local-container:false}") boolean localContainer,
            @Value("${videoops.auth.enabled:false}") boolean auth,
            @Value("${videoops.ownership.enabled:false}") boolean ownership,
            @Value("${videoops.quota.enabled:false}") boolean quota,
            Environment environment) {
        boolean production=environment.acceptsProfiles(Profiles.of("prod & !local"));
        requireSafeDeployment(address,localContainer,production,auth,ownership,quota);
        return new StorageCleanupService(jdbc,s3,tx,bucket,onlyKey,batch,grace,rate,dryRun);
    }

    // Same address rule as AuthSecurityConfig: localhost, the local container (0.0.0.0 + local-container flag),
    // or the production API (prod profile, any address behind the reverse proxy).
    static void requireSafeDeployment(String address,boolean localContainer,boolean production,boolean auth,boolean ownership,boolean quota){
        boolean allowedAddress=production || "127.0.0.1".equals(address) || (localContainer && "0.0.0.0".equals(address));
        if(!allowedAddress||!auth||!ownership||!quota)
            throw new IllegalStateException("Cleanup requires localhost, the local container or production, with auth, ownership and quota enabled");
    }

    @Bean
    @ConditionalOnProperty(name="videoops.retention.enabled",havingValue="true")
    RetentionCleanupService retentionCleanupService(JdbcTemplate jdbc,ObjectProvider<OwnedJobDeletionService> deletion,
            @Value("${AWS_S3_BUCKET}") String bucket,
            PlanCatalog plans,
            @Value("${videoops.retention.batch-size:20}") int batch,
            @Value("${videoops.retention.dry-run:true}") boolean dryRun) {
        var service=deletion.getIfAvailable();
        if(service==null) throw new IllegalStateException("Retention requires the workspace delete service (auth and ownership enabled)");
        return new RetentionCleanupService(jdbc,service,bucket,plans,batch,dryRun);
    }

    @Bean(name="videoopsCleanupTaskScheduler", defaultCandidate=false)
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler videoopsCleanupTaskScheduler(){
        var scheduler=new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);scheduler.setThreadNamePrefix("videoops-cleanup-");
        return scheduler;
    }
    @Bean CleanupScheduler cleanupScheduler(StorageCleanupService cleanup,ObjectProvider<RetentionCleanupService> retention){
        return new CleanupScheduler(cleanup,retention.getIfAvailable());
    }
    public static class CleanupScheduler {
        private final StorageCleanupService cleanup;
        private final RetentionCleanupService retention;
        public CleanupScheduler(StorageCleanupService cleanup,RetentionCleanupService retention){
            this.cleanup=cleanup;this.retention=retention;
        }
        @Scheduled(scheduler="videoopsCleanupTaskScheduler",fixedDelayString="${videoops.cleanup.poll-delay-ms:3600000}",initialDelayString="${videoops.cleanup.initial-delay-ms:10000}")
        public void tick(){
            // Retention first, then storage cleanup (abandoned uploads, old rate windows).
            // A failure in one is logged and does not stop the other.
            if(retention!=null){
                try {retention.runOnce();}
                catch(RuntimeException error){LoggerFactory.getLogger(CleanupScheduler.class).error("Retention cycle failed",error);}
            }
            try {cleanup.runOnce();}
            catch(RuntimeException error){LoggerFactory.getLogger(CleanupScheduler.class).error("Cleanup cycle failed",error);}
        }
    }
}