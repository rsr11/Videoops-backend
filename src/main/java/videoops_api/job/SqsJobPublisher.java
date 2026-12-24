package videoops_api.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageRequest;
import software.amazon.awssdk.services.sqs.model.SendMessageResponse;

import java.util.Objects;
import java.util.UUID;

@Service
@Profile("local | prod")
public class SqsJobPublisher {

    private final SqsClient sqsClient;
    private final String queueUrl;

    public SqsJobPublisher(
            SqsClient sqsClient,
            @Value("${AWS_SQS_QUEUE_URL}") String queueUrl
    ) {
        this.sqsClient = sqsClient;
        this.queueUrl = queueUrl;
    }

    public String publish(UUID eventId, UUID jobId) {

        Objects.requireNonNull(eventId);
        Objects.requireNonNull(jobId);

        String messageBody = """
            {
              "schemaVersion": 1,
              "eventType": "RENDER_REQUESTED",
              "eventId": "%s",
              "jobId": "%s"
            }
            """.formatted(eventId, jobId);

        SendMessageRequest request =
            SendMessageRequest.builder()
                .queueUrl(queueUrl)
                .messageBody(messageBody)
                .build();

        SendMessageResponse response =
            sqsClient.sendMessage(request);

        return response.messageId();
    }
}