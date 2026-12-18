
package videoops_api.worker;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.stereotype.Component;
import org.springframework.context.annotation.Profile;

import java.util.Objects;


@Component
@Profile("worker")
public class WorkerMessageParser {

    private final JsonMapper jsonMapper;

    public WorkerMessageParser(JsonMapper jsonMapper) {
        this.jsonMapper = Objects.requireNonNull(jsonMapper);
    }

    public RenderJobMessage parse(String body) {

        if (body == null || body.isBlank()) {
            throw new IllegalArgumentException(
                "SQS message body is required"
            );
        }

        RenderJobMessage message;

        try {
            message = jsonMapper.readValue(
                body,
                RenderJobMessage.class
            );
        } catch (JacksonException e) {
            throw new IllegalArgumentException(
                "Invalid SQS message JSON",
                e
            );
        }

        if (message == null ||
                message.schemaVersion() != 1) {
            throw new IllegalArgumentException(
                "Unsupported message schema version"
            );
        }

        if (!"RENDER_REQUESTED".equals(
                message.eventType())) {
            throw new IllegalArgumentException(
                "Unsupported event type"
            );
        }

        if (message.eventId() == null ||
                message.jobId() == null) {
            throw new IllegalArgumentException(
                "Event ID and Job ID are required"
            );
        }

        return message;
    }
}
