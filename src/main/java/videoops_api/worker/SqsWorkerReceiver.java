
package videoops_api.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageRequest;
import software.amazon.awssdk.services.sqs.model.ReceiveMessageResponse;

import java.util.Optional;

@Service
@Profile("worker")
public class SqsWorkerReceiver {

    private final SqsClient sqsClient;
    private final WorkerMessageParser parser;
    private final String queueUrl;

    public SqsWorkerReceiver(
            SqsClient sqsClient,
            WorkerMessageParser parser,
            @Value("${AWS_SQS_QUEUE_URL}") String queueUrl
    ) {
        this.sqsClient = sqsClient;
        this.parser = parser;
        this.queueUrl = queueUrl;
    }

    public Optional<ReceivedRenderJob> receiveOne() {

        ReceiveMessageRequest request =
            ReceiveMessageRequest.builder()
                .queueUrl(queueUrl)
                .maxNumberOfMessages(1)
                .waitTimeSeconds(20)
                .visibilityTimeout(30)
                .build();

        ReceiveMessageResponse response =
            sqsClient.receiveMessage(request);

        if (response.messages().isEmpty()) {
            return Optional.empty();
        }

        Message message = response.messages().get(0);

        if (message.receiptHandle() == null ||
                message.receiptHandle().isBlank()) {
            throw new IllegalArgumentException(
                "Missing SQS receipt handle"
            );
        }

        RenderJobMessage payload =
            parser.parse(message.body());

        return Optional.of(
            new ReceivedRenderJob(
                message.messageId(),
                message.receiptHandle(),
                payload
            )
        );
    }
}
