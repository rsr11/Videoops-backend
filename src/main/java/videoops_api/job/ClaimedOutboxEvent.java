
package videoops_api.job;

import java.time.OffsetDateTime;
import java.util.UUID;

public record ClaimedOutboxEvent(
    UUID eventId,
    UUID jobId,
    String eventType,
    int attemptCount,
    OffsetDateTime lockedUntil
) {}
