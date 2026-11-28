
package videoops_api.worker;

import java.util.UUID;

public record RenderJobMessage(
    int schemaVersion,
    String eventType,
    UUID eventId,
    UUID jobId
) {}
