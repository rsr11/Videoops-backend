package videoops_api.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.util.ArrayList;
import java.util.List;

/**
 * Refuses to start a production API (profile prod) unless it is configured on purpose:
 * https origin, every protection on, and no development-only route or runner enabled.
 * application-prod.properties sets the switches; the server's environment supplies the secrets.
 * The production worker runs with the worker profile only, never together with prod.
 */
@Configuration(proxyBeanMethods = false)
@Profile("prod")
public class ProductionGuard {
    public ProductionGuard(Environment env) {
        check(env);
    }

    static void check(Environment env) {
        List<String> problems = new ArrayList<>();
        if (env.acceptsProfiles(Profiles.of("local"))) problems.add("prod cannot run together with the local profile");
        if (env.acceptsProfiles(Profiles.of("worker"))) problems.add("run the worker with the worker profile only, not with prod");

        String origin = env.getProperty("videoops.public.origin", "");
        try {
            PublicOrigin.validate(origin);
            if (!origin.startsWith("https://")) problems.add("videoops.public.origin must be https in production");
        } catch (IllegalStateException error) {
            problems.add("set videoops.public.origin (VIDEOOPS_PUBLIC_ORIGIN) to the https site address");
        }

        for (String on : List.of("videoops.auth.enabled", "videoops.auth.google.enabled", "videoops.auth.sessions.enabled",
                "videoops.ownership.enabled", "videoops.quota.enabled")) {
            if (!env.getProperty(on, Boolean.class, false)) problems.add(on + " must be true");
        }
        for (String off : List.of("videoops.deployment.local-container", "videoops.recovery.enabled",
                "videoops.dispatch.manual.enabled", "videoops.storage.download.enabled", "videoops.jobs.query.enabled",
                "videoops.worker.polling.enabled")) {
            if (env.getProperty(off, Boolean.class, false)) problems.add(off + " must be false");
        }
        if (!"native".equalsIgnoreCase(env.getProperty("server.forward-headers-strategy", "")))
            problems.add("server.forward-headers-strategy must be native, so rate limits see the real client address");
        if (env.getProperty("server.tomcat.remoteip.internal-proxies", "").isBlank())
            problems.add("set server.tomcat.remoteip.internal-proxies to the reverse proxy's addresses");
        if (env.getProperty("videoops.auth.google.client-id", "").isBlank())
            problems.add("set videoops.auth.google.client-id (GOOGLE_CLIENT_ID)");
        if (env.getProperty("videoops.auth.jwt-secret-base64", "").isBlank())
            problems.add("set videoops.auth.jwt-secret-base64 (VIDEOOPS_JWT_SECRET_BASE64), a new production secret");

        if (!problems.isEmpty())
            throw new IllegalStateException("Production configuration refused: " + String.join("; ", problems));
    }
}