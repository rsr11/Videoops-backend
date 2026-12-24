package videoops_api.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

@Configuration
@Profile({"local", "prod", "worker"})
public class S3Config {

    // Generate presigned upload URLs
    @Bean(destroyMethod = "close")
    public S3Presigner s3Presigner(
            @Value("${AWS_REGION}") String region
    ) {
        return S3Presigner.builder()
                .region(Region.of(region))
                .build();
    }

    // Interact with AWS S3 directly
    @Bean(destroyMethod = "close")
    public S3Client s3Client(
            @Value("${AWS_REGION}") String region
    ) {
        return S3Client.builder()
                .region(Region.of(region))
                .build();
    }
}