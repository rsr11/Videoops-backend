package videoops_api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.EnableScheduling;

import videoops_api.job.AutomaticOutboxDispatcher;
import videoops_api.job.OutboxDispatchService;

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
}