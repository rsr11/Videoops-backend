
package videoops_api.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;

@Service
public class OutboxCompletionService {

    private final JdbcTemplate jdbcTemplate;

    public OutboxCompletionService(
            JdbcTemplate jdbcTemplate
    ) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean markSent(
            ClaimedOutboxEvent event
    ) {
        Objects.requireNonNull(event);

        String sql = """
            UPDATE job_outbox
            SET
                status = 'SENT',
                sent_at = NOW(),
                locked_until = NULL,
                last_error = NULL
            WHERE id = ?
              AND status = 'IN_FLIGHT'
              AND attempt_count = ?
              AND locked_until = ?
              AND locked_until > NOW()
            """;

        int updated = jdbcTemplate.update(
            sql,
            event.eventId(),
            event.attemptCount(),
            event.lockedUntil()
        );

        return updated == 1;
    }
}
