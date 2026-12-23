package videoops_api.plan;

/** A user's plan (videoops_users.plan). Only FREE is assigned during the beta. */
public enum Plan {
    FREE, PRO, AGENCY;

    /** Unknown or missing stored values fall back to FREE, the most restrictive plan. */
    public static Plan fromStored(String value) {
        if (value == null) return FREE;
        for (Plan plan : values()) {
            if (plan.name().equals(value)) return plan;
        }
        return FREE;
    }
}