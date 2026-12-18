
package videoops_api.worker;

import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

@Service
@Profile("worker")
public class WorkerJobLeaseService {

    private final JdbcTemplate jdbcTemplate;

    public WorkerJobLeaseService(
            JdbcTemplate jdbcTemplate
    ) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public boolean renew(
            UUID jobId,
            UUID claimToken
    ) {

        Objects.requireNonNull(
            jobId,
            "Job ID is required"
        );

        Objects.requireNonNull(
            claimToken,
            "Claim token is required"
        );

        String sql = """
            UPDATE render_jobs
            SET
                worker_lease_until = GREATEST(
                    worker_lease_until,
                    NOW() + (? * INTERVAL '1 second')
                )
            WHERE id = ?
              AND status = 'PROCESSING'
              AND worker_claim_token = ?
              AND worker_lease_until > NOW()
            """;

        int updated = jdbcTemplate.update(
            sql,
            WorkerLeasePolicy.LEASE.getSeconds(),
            jobId,
            claimToken
        );

        return updated == 1;
    }
}
