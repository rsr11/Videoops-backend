package videoops_api.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** Checks the production settings that live in deploy/ rather than in application-*.properties. */
class DeployFilesTest {
    static final Path DEPLOY = Path.of("deploy");

    @Test void workerSweepEnvironmentVariableReachesTheSetting() throws Exception {
        String compose = Files.readString(DEPLOY.resolve("compose.prod.yaml"));
        var match = Pattern.compile("VIDEOOPS_WORKER_EXPIRY_SWEEP_INTERVAL_MS:\\s*\"(\\d+)\"").matcher(compose);
        assertTrue(match.find(), "the production worker must set its idle sweep interval");
        assertEquals("21600000", match.group(1), "every 6 hours");

        // The same variable name, as Docker passes it, must bind to the property WorkerPollingLoop reads.
        var environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test-env",
            Map.of("VIDEOOPS_WORKER_EXPIRY_SWEEP_INTERVAL_MS", match.group(1))));
        ConfigurationPropertySources.attach(environment);
        assertEquals("21600000", environment.resolvePlaceholders("${videoops.worker.expiry-sweep-interval-ms:3600000}"));
    }

    @Test void caddyLimitsApiRequestBodies() throws Exception {
        String caddy = Files.readString(DEPLOY.resolve("Caddyfile"));
        int api = caddy.indexOf("handle /api/* {");
        assertTrue(api >= 0, "the API block must exist");
        int proxy = caddy.indexOf("reverse_proxy api:8080", api);
        String block = caddy.substring(api, proxy);
        assertTrue(Pattern.compile("request_body\\s*\\{\\s*max_size 1MB\\s*}").matcher(block).find(),
            "API request bodies must be limited before they are proxied");
    }
}