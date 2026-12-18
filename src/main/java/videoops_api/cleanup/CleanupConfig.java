package videoops_api.cleanup;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.PlatformTransactionManager;
import software.amazon.awssdk.services.s3.S3Client;

@Configuration(proxyBeanMethods=false)
@Profile("local & !worker")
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
            @Value("${videoops.auth.enabled:false}") boolean auth,
            @Value("${videoops.ownership.enabled:false}") boolean ownership,
            @Value("${videoops.quota.enabled:false}") boolean quota) {
        if(!"127.0.0.1".equals(address)||!auth||!ownership||!quota)
            throw new IllegalStateException("Cleanup requires localhost with auth, ownership and quota enabled");
        return new StorageCleanupService(jdbc,s3,tx,bucket,onlyKey,batch,grace,rate,dryRun);
    }
    @Bean(name="videoopsCleanupTaskScheduler", defaultCandidate=false)
    org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler videoopsCleanupTaskScheduler(){
        var scheduler=new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        scheduler.setPoolSize(1);scheduler.setThreadNamePrefix("videoops-cleanup-");
        return scheduler;
    }
    @Bean CleanupScheduler cleanupScheduler(StorageCleanupService cleanup){return new CleanupScheduler(cleanup);}
    public static class CleanupScheduler {
        private final StorageCleanupService cleanup;
        public CleanupScheduler(StorageCleanupService cleanup){this.cleanup=cleanup;}
        @Scheduled(scheduler="videoopsCleanupTaskScheduler",fixedDelayString="${videoops.cleanup.poll-delay-ms:3600000}",initialDelayString="${videoops.cleanup.initial-delay-ms:10000}")
        public void tick(){
            try {cleanup.runOnce();}
            catch(RuntimeException error){LoggerFactory.getLogger(CleanupScheduler.class).error("Cleanup cycle failed",error);}
        }
    }
}
