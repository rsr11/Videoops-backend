
package videoops_api.worker;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class WorkerMessageParserTest {

    private final WorkerMessageParser parser =
        new WorkerMessageParser(
            JsonMapper.builder().build()
        );

    private final UUID eventId = UUID.randomUUID();
    private final UUID jobId = UUID.randomUUID();

    private String validMessage() {
        return """
            {
              "schemaVersion": 1,
              "eventType": "RENDER_REQUESTED",
              "eventId": "%s",
              "jobId": "%s"
            }
            """.formatted(eventId, jobId);
    }

    @Test
    void shouldParseValidMessage() {

        RenderJobMessage message =
            parser.parse(validMessage());

        assertEquals(1, message.schemaVersion());
        assertEquals("RENDER_REQUESTED", message.eventType());
        assertEquals(eventId, message.eventId());
        assertEquals(jobId, message.jobId());
    }

    @Test
    void shouldRejectUnsupportedSchema() {

        String body = validMessage()
            .replace("\"schemaVersion\": 1",
                     "\"schemaVersion\": 2");

        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse(body)
        );
    }

    @Test
    void shouldRejectUnknownEventType() {

        String body = validMessage()
            .replace("RENDER_REQUESTED", "UNKNOWN_EVENT");

        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse(body)
        );
    }

    @Test
    void shouldRejectInvalidJobId() {

        String body = validMessage()
            .replace(jobId.toString(), "invalid-uuid");

        assertThrows(
            IllegalArgumentException.class,
            () -> parser.parse(body)
        );
    }
}
