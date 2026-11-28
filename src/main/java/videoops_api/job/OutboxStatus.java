
package videoops_api.job;

public enum OutboxStatus {
    PENDING,
    IN_FLIGHT,
    SENT,
    DEAD
}
