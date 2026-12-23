package videoops_api.plan;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Used by the worker: the limits of the plan that owns a job (FREE for legacy jobs without an owner). */
@Component
public class JobPlanLookup {
    private final JdbcTemplate jdbc;
    private final PlanCatalog plans;

    public JobPlanLookup(JdbcTemplate jdbc, PlanCatalog plans) {
        this.jdbc = jdbc;
        this.plans = plans;
    }

    public PlanLimits limitsForJob(UUID jobId) {
        var stored = jdbc.query("""
            SELECT u.plan FROM render_jobs j LEFT JOIN videoops_users u ON u.id = j.owner_id WHERE j.id = ?
            """, (rs, n) -> rs.getString(1), jobId);
        return plans.limits(Plan.fromStored(stored.isEmpty() ? null : stored.getFirst()));
    }
}