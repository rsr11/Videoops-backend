package videoops_api.plan;

/** Limits that depend on the user's plan. */
public record PlanLimits(long monthlyJobs, long dailyJobs, long activeJobs,
                         int maxVideoSeconds, long maxUploadBytes, int retentionDays) {}