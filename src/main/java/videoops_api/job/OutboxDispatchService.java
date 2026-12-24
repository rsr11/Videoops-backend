package videoops_api.job;

import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
@Profile("local | prod")
public class OutboxDispatchService {

    private static final Duration LEASE =
            Duration.ofMinutes(2);

    private final OutboxClaimService claimService;
    private final SqsJobPublisher publisher;
    private final OutboxCompletionService completionService;
    private final OutboxRetryService retryService;

    public OutboxDispatchService(
            OutboxClaimService claimService,
            SqsJobPublisher publisher,
            OutboxCompletionService completionService,
            OutboxRetryService retryService
    ) {
        this.claimService = claimService;
        this.publisher = publisher;
        this.completionService = completionService;
        this.retryService = retryService;
    }

    // Existing functionality: claim any eligible event
    public boolean dispatchOnce() {
        return dispatchClaim(
            claimService.claimNext(LEASE)
        );
    }

    // New functionality: dispatch one specified job
    public boolean dispatchJob(UUID jobId) {
        Objects.requireNonNull(jobId, "Job ID required");

        return dispatchClaim(
            claimService.claimForJob(jobId, LEASE)
        );
    }

    // Shared publishing logic
    private boolean dispatchClaim(
            Optional<ClaimedOutboxEvent> optionalEvent
    ) {
        if (optionalEvent.isEmpty()) {
            return false;
        }

        ClaimedOutboxEvent event =
                optionalEvent.get();

        String messageId;

        try {
            messageId = publisher.publish(
                event.eventId(),
                event.jobId()
            );

            if (messageId == null ||
                    messageId.isBlank()) {
                throw new IllegalStateException(
                    "SQS returned no message ID"
                );
            }

        } catch (RuntimeException publishError) {

            try {
                boolean updated = retryService.recordFailure(
                    event,
                    "SQS publishing failed: " +
                        publishError.getClass()
                            .getSimpleName()
                );

                if (!updated) {
                    publishError.addSuppressed(
                        new IllegalStateException(
                            "Outbox claim is no longer valid"
                        )
                    );
                }

            } catch (RuntimeException retryError) {
                publishError.addSuppressed(retryError);
            }

            throw publishError;
        }

        boolean completed =
                completionService.markSent(event);

        if (!completed) {
            throw new IllegalStateException(
                "Outbox claim expired or superseded: "
                    + event.eventId()
            );
        }

        return true;
    }
}