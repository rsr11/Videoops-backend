
package videoops_api.job;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

@Service
public class OutboxClaimService {

    private final JdbcTemplate jdbcTemplate;

    public OutboxClaimService(
            JdbcTemplate jdbcTemplate
    ) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional
    public Optional<ClaimedOutboxEvent> claimNext(
            Duration lease
    ) {

        if (lease == null ||
                lease.compareTo(Duration.ofSeconds(1)) < 0 ||
                lease.compareTo(Duration.ofHours(12)) > 0) {
            throw new IllegalArgumentException(
                "Lease must be between 1 second and 12 hours"
            );
        }

        // 1. Recover expired events that exhausted retries.
        jdbcTemplate.update("""
            UPDATE job_outbox
            SET
                status = 'DEAD',
                locked_until = NULL,
                last_error = COALESCE(
                    last_error,
                    'Dispatch lease expired after maximum attempts'
                )
            WHERE status = 'IN_FLIGHT'
              AND attempt_count >= ?
              AND locked_until <= NOW()
            """,
            OutboxRetryService.MAX_ATTEMPTS
        );

        // 2. Atomically claim one eligible event.
        String sql = """
            WITH candidate AS (
                SELECT id
                FROM job_outbox
                WHERE attempt_count < ?
                  AND (
                      (
                          status = 'PENDING'
                          AND next_attempt_at <= NOW()
                      )
                      OR
                      (
                          status = 'IN_FLIGHT'
                          AND locked_until <= NOW()
                      )
                  )
                ORDER BY created_at, id
                FOR UPDATE SKIP LOCKED
                LIMIT 1
            )
            UPDATE job_outbox AS o
            SET
                status = 'IN_FLIGHT',
                attempt_count = o.attempt_count + 1,
                locked_until = NOW()
                    + (? * INTERVAL '1 second')
            FROM candidate AS c
            WHERE o.id = c.id
            RETURNING
                o.id,
                o.job_id,
                o.event_type,
                o.attempt_count,
                o.locked_until
            """;

        var events = jdbcTemplate.query(
            sql,
            ps -> {
                ps.setInt(
                    1,
                    OutboxRetryService.MAX_ATTEMPTS
                );
                ps.setLong(2, lease.getSeconds());
            },
            (rs, rowNum) -> new ClaimedOutboxEvent(
                rs.getObject("id", UUID.class),
                rs.getObject("job_id", UUID.class),
                rs.getString("event_type"),
                rs.getInt("attempt_count"),
                rs.getObject(
                    "locked_until",
                    OffsetDateTime.class
                )
            )
        );

        return events.stream().findFirst();
    }


@Transactional
public Optional<ClaimedOutboxEvent> claimForJob(
        UUID jobId,
        Duration lease
) {

    Objects.requireNonNull(jobId, "Job ID is required");

    if (lease == null ||
            lease.compareTo(Duration.ofSeconds(1)) < 0 ||
            lease.compareTo(Duration.ofHours(12)) > 0) {
        throw new IllegalArgumentException(
            "Lease must be between 1 second and 12 hours"
        );
    }

    String sql = """
        WITH candidate AS (
            SELECT id
            FROM job_outbox
            WHERE job_id = ?
              AND event_type = 'RENDER_REQUESTED'
              AND attempt_count < ?
              AND (
                  (
                      status = 'PENDING'
                      AND next_attempt_at <= NOW()
                  )
                  OR
                  (
                      status = 'IN_FLIGHT'
                      AND locked_until <= NOW()
                  )
              )
            ORDER BY created_at, id
            FOR UPDATE SKIP LOCKED
            LIMIT 1
        )
        UPDATE job_outbox AS o
        SET
            status = 'IN_FLIGHT',
            attempt_count = o.attempt_count + 1,
            locked_until = NOW()
                + (? * INTERVAL '1 second')
        FROM candidate AS c
        WHERE o.id = c.id
        RETURNING
            o.id,
            o.job_id,
            o.event_type,
            o.attempt_count,
            o.locked_until
        """;

    var events = jdbcTemplate.query(
        sql,
        ps -> {
            ps.setObject(1, jobId);
            ps.setInt(
                2,
                OutboxRetryService.MAX_ATTEMPTS
            );
            ps.setLong(3, lease.getSeconds());
        },
        (rs, rowNum) -> new ClaimedOutboxEvent(
            rs.getObject("id", UUID.class),
            rs.getObject("job_id", UUID.class),
            rs.getString("event_type"),
            rs.getInt("attempt_count"),
            rs.getObject(
                "locked_until",
                OffsetDateTime.class
            )
        )
    );

    return events.stream().findFirst();
}


}
