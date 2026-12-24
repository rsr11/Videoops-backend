package videoops_api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;

@Configuration
@Profile({"local", "prod", "worker"})
public class SqsConfig {

    @Bean(destroyMethod = "close")
    public SqsClient sqsClient(
            @Value("${AWS_REGION}") String region
    ) {
        return SqsClient.builder()
                .region(Region.of(region))
                .build();
    }
}