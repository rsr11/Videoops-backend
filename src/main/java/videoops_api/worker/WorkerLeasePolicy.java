
package videoops_api.worker;

import java.time.Duration;

public final class WorkerLeasePolicy {

    public static final Duration LEASE =
        Duration.ofMinutes(10);

    private WorkerLeasePolicy() {
    }
}
