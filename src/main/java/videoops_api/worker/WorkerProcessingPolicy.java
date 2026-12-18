package videoops_api.worker;

public final class WorkerProcessingPolicy {
    public static final int MAX_ATTEMPTS = 5;
    public static final int INITIAL_VISIBILITY_SECONDS = 120;
    public static final int HEARTBEAT_INTERVAL_SECONDS = 30;
    public static final int DEFAULT_REDELIVERY_DELAY_SECONDS = 60;

    private WorkerProcessingPolicy() {}
}
