
package videoops_api.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
public class OutboxRetryService {

    static final int MAX_ATTEMPTS = 5;

    private final JdbcTemplate jdbcTemplate;

    public OutboxRetryService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean recordFailure(
            ClaimedOutboxEvent event,
            String reason
    ) {
        Objects.requireNonNull(event);

        if (event.attemptCount() < 1) {
            throw new IllegalArgumentException(
                "Invalid attempt count"
            );
        }

        // Exponential backoff: 10, 20, 40, 80 seconds
        long delaySeconds = Math.min(
            300L,
            10L * (1L << Math.min(
                event.attemptCount() - 1, 10
            ))
        );

        String safeReason =
            reason == null || reason.isBlank()
                ? "SQS publishing failed"
                : reason.substring(
                    0, Math.min(reason.length(), 500)
                );

        String sql = """
            UPDATE job_outbox
            SET
                status = CASE
                    WHEN attempt_count >= ?
                        THEN 'DEAD'
                    ELSE 'PENDING'
                END,
                next_attempt_at = CASE
                    WHEN attempt_count >= ?
                        THEN next_attempt_at
                    ELSE NOW() +
                        (? * INTERVAL '1 second')
                END,
                locked_until = NULL,
                last_error = ?
            WHERE id = ?
              AND status = 'IN_FLIGHT'
              AND attempt_count = ?
              AND locked_until = ?
              AND locked_until > NOW()
            """;

        int updated = jdbcTemplate.update(
            sql,
            MAX_ATTEMPTS,
            MAX_ATTEMPTS,
            delaySeconds,
            safeReason,
            event.eventId(),
            event.attemptCount(),
            event.lockedUntil()
        );

        return updated == 1;
    }
}
