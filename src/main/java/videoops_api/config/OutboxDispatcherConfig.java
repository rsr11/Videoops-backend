package videoops_api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

import videoops_api.job.AutomaticOutboxDispatcher;
import videoops_api.job.ImmediateOutboxDispatcher;
import videoops_api.job.OutboxDispatchService;

import java.util.concurrent.Executors;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@Profile("(local | prod) & !worker")
@ConditionalOnProperty(
    name = "videoops.outbox.dispatcher.enabled",
    havingValue = "true",
    matchIfMissing = false
)
public class OutboxDispatcherConfig {

    @Bean
    public AutomaticOutboxDispatcher automaticOutboxDispatcher(
            OutboxDispatchService dispatcher,

            @Value("${videoops.outbox.dispatcher.batch-size:10}")
            int batchSize,

            @Value("${videoops.dispatch.manual.enabled:false}")
            boolean manualDispatchEnabled
    ) {

        return new AutomaticOutboxDispatcher(
            dispatcher,
            batchSize,
            manualDispatchEnabled
        );
    }

    // Sends a new job to SQS right after it is saved; the scheduled poll above is the backup.
    @Bean(destroyMethod = "close")
    public ImmediateOutboxDispatcher immediateOutboxDispatcher(OutboxDispatchService dispatcher) {
        return new ImmediateOutboxDispatcher(dispatcher, Executors.newSingleThreadExecutor(
            Thread.ofPlatform().name("videoops-outbox-immediate").daemon().factory()));
    }
}