package videoops_api.plan;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import videoops_api.workspace.OwnedStorageService;

import java.util.EnumMap;
import java.util.Map;

/**
 * Limits per plan. Defaults below are the beta plan table; every value can be overridden with
 * videoops.plans.<plan>.<setting> (for example VIDEOOPS_PLANS_FREE_DAILY_JOBS=10 in .env).
 *
 * max-upload-bytes cannot exceed OwnedStorageService.MAX_BYTES (100 MB) until larger uploads
 * are supported, so PRO and AGENCY also default to 100 MB for now.
 */
@Component
public class PlanCatalog {
    private final Map<Plan, PlanLimits> limits = new EnumMap<>(Plan.class);

    public PlanCatalog(Environment env) {
        // active-jobs = how many jobs may wait or run at once. It matches the daily limit, so a user can
        // queue a whole day's allowance in one go (bulk); the worker still converts them one after another.
        limits.put(Plan.FREE, read(env, "free", new PlanLimits(30, 5, 5, 120, OwnedStorageService.MAX_BYTES, 7)));
        limits.put(Plan.PRO, read(env, "pro", new PlanLimits(300, 50, 50, 300, OwnedStorageService.MAX_BYTES, 30)));
        limits.put(Plan.AGENCY, read(env, "agency", new PlanLimits(1500, 200, 200, 600, OwnedStorageService.MAX_BYTES, 90)));
    }

    public PlanLimits limits(Plan plan) {
        return limits.get(plan == null ? Plan.FREE : plan);
    }

    private static PlanLimits read(Environment env, String name, PlanLimits d) {
        String p = "videoops.plans." + name + ".";
        var l = new PlanLimits(
            env.getProperty(p + "monthly-jobs", Long.class, d.monthlyJobs()),
            env.getProperty(p + "daily-jobs", Long.class, d.dailyJobs()),
            env.getProperty(p + "active-jobs", Long.class, d.activeJobs()),
            env.getProperty(p + "max-video-seconds", Integer.class, d.maxVideoSeconds()),
            env.getProperty(p + "max-upload-bytes", Long.class, d.maxUploadBytes()),
            env.getProperty(p + "retention-days", Integer.class, d.retentionDays()));
        if (l.monthlyJobs() < 1 || l.dailyJobs() < 1 || l.activeJobs() < 1 || l.activeJobs() > l.dailyJobs()
                || l.maxVideoSeconds() < 1 || l.maxVideoSeconds() > 3600
                || l.maxUploadBytes() < 1 || l.maxUploadBytes() > OwnedStorageService.MAX_BYTES
                || l.retentionDays() < 1 || l.retentionDays() > 3650) {
            throw new IllegalStateException("Invalid limits for plan " + name
                + " (active-jobs may not exceed daily-jobs; max-upload-bytes may not exceed " + OwnedStorageService.MAX_BYTES + ")");
        }
        return l;
    }
}