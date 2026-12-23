
package videoops_api.worker;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.DeleteMessageRequest;

import java.util.Objects;

@Service
@Profile("worker")
public class WorkerSqsAcknowledgementService {

    private final SqsClient sqsClient;
    private final JdbcTemplate jdbcTemplate;
    private final String queueUrl;

    public WorkerSqsAcknowledgementService(
            SqsClient sqsClient,
            JdbcTemplate jdbcTemplate,
            @Value("${AWS_SQS_QUEUE_URL}") String queueUrl
    ) {
        this.sqsClient = sqsClient;
        this.jdbcTemplate = jdbcTemplate;
        this.queueUrl = Objects.requireNonNull(queueUrl);

        if (queueUrl.isBlank()) {
            throw new IllegalArgumentException(
                "SQS queue URL is required"
            );
        }
    }

    /**
     * A FAILED job is final (permanent failure or all attempts used), so its message has
     * nothing left to do. Deleting it stops pointless redeliveries until the dead-letter queue.
     */
    public boolean acknowledgeIfFailed(ReceivedRenderJob received) {
        Objects.requireNonNull(received);
        if (received.payload() == null || received.payload().jobId() == null
                || received.payload().eventId() == null) {
            throw new IllegalArgumentException("Valid job and event IDs required");
        }
        String receiptHandle = received.receiptHandle();
        if (receiptHandle == null || receiptHandle.isBlank()) {
            throw new IllegalArgumentException("Valid SQS receipt handle required");
        }
        Boolean failed = jdbcTemplate.queryForObject("""
            SELECT EXISTS (
                SELECT 1 FROM render_jobs AS j JOIN job_outbox AS o ON o.job_id = j.id
                WHERE j.id = ? AND o.id = ? AND o.event_type = 'RENDER_REQUESTED'
                  AND o.status = 'SENT' AND j.status = 'FAILED'
            )
            """, Boolean.class, received.payload().jobId(), received.payload().eventId());
        if (!Boolean.TRUE.equals(failed)) {
            return false;
        }
        sqsClient.deleteMessage(DeleteMessageRequest.builder()
            .queueUrl(queueUrl).receiptHandle(receiptHandle).build());
        return true;
    }

    public boolean acknowledgeIfCompleted(
            ReceivedRenderJob received
    ) {
        Objects.requireNonNull(received);

        if (received.payload() == null ||
                received.payload().jobId() == null ||
                received.payload().eventId() == null) {
            throw new IllegalArgumentException(
                "Valid job and event IDs required"
            );
        }

        String receiptHandle = received.receiptHandle();

        if (receiptHandle == null ||
                receiptHandle.isBlank()) {
            throw new IllegalArgumentException(
                "Valid SQS receipt handle required"
            );
        }

        // Confirm the job was completed and its
        // matching outbox event was dispatched.
        String sql = """
            SELECT EXISTS (
                SELECT 1
                FROM render_jobs AS j
                JOIN job_outbox AS o
                    ON o.job_id = j.id
                WHERE j.id = ?
                  AND o.id = ?
                  AND o.event_type = 'RENDER_REQUESTED'
                  AND o.status = 'SENT'
                  AND j.status = 'COMPLETED'
                  AND j.output_bucket IS NOT NULL
                  
AND j.output_s3_key IS NOT NULL
AND j.output_s3_key LIKE (
    'outputs/' || j.id::text || '/%'
)

                  AND j.output_size_bytes > 0
                  AND j.output_etag IS NOT NULL
                  AND j.output_uploaded_at IS NOT NULL
            )
            """;

        Boolean completed = jdbcTemplate.queryForObject(
            sql,
            Boolean.class,
            received.payload().jobId(),
            received.payload().eventId()
        );

        if (!Boolean.TRUE.equals(completed)) {
            return false;
        }

        // The database confirms completion.
        // Now acknowledge the SQS delivery.
        DeleteMessageRequest request =
            DeleteMessageRequest.builder()
                .queueUrl(queueUrl)
                .receiptHandle(receiptHandle)
                .build();

        sqsClient.deleteMessage(request);

        return true;
    }
}