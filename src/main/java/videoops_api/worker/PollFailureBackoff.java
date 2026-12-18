package videoops_api.worker;

import java.util.concurrent.ThreadLocalRandom;

/** Equal jitter: half to full exponential cap. Only one polling thread owns this state. */
final class PollFailureBackoff {
    private int failures;

    long nextDelayMillis() {
        failures = Math.min(7, failures + 1);
        long cap = Math.min(60_000L, 1_000L << (failures - 1));
        return ThreadLocalRandom.current().nextLong(cap / 2, cap + 1);
    }

    int failures() { return failures; }
    void reset() { failures = 0; }
}
