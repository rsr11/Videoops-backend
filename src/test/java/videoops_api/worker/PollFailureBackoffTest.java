package videoops_api.worker;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PollFailureBackoffTest {
    @Test void firstFailureWaitsBetweenHalfAndOneSecond() {
        var b = new PollFailureBackoff();
        long delay = b.nextDelayMillis();
        assertTrue(delay >= 500 && delay <= 1000);
        assertEquals(1, b.failures());
    }
    @Test void increasesExponentialBounds() {
        var b = new PollFailureBackoff();
        for (int i = 0; i < 6; i++) {
            long cap = 1000L << i;
            long delay = b.nextDelayMillis();
            assertTrue(delay >= cap / 2 && delay <= cap);
        }
    }
    @Test void neverExceedsOneMinute() {
        var b = new PollFailureBackoff();
        for (int i = 0; i < 100; i++) {
            long delay = b.nextDelayMillis();
            assertTrue(delay <= 60000);
            if (i >= 6) assertTrue(delay >= 30000);
        }
    }
    @Test void successfulPollResetsDelay() {
        var b = new PollFailureBackoff();
        for (int i = 0; i < 10; i++) b.nextDelayMillis();
        b.reset();
        assertEquals(0, b.failures());
        long delay = b.nextDelayMillis();
        assertTrue(delay >= 500 && delay <= 1000);
    }
}
