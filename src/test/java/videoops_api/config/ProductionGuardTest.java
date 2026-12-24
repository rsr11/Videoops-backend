package videoops_api.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class ProductionGuardTest {
    static MockEnvironment valid() {
        var env = new MockEnvironment()
            .withProperty("videoops.public.origin", "https://videoops.example.com")
            .withProperty("videoops.auth.enabled", "true").withProperty("videoops.auth.google.enabled", "true")
            .withProperty("videoops.auth.sessions.enabled", "true").withProperty("videoops.ownership.enabled", "true")
            .withProperty("videoops.quota.enabled", "true")
            .withProperty("videoops.auth.google.client-id", "prod.apps.googleusercontent.com")
            .withProperty("videoops.auth.jwt-secret-base64", "c2VjcmV0")
            .withProperty("server.forward-headers-strategy", "native")
            .withProperty("server.tomcat.remoteip.internal-proxies", "127\\.0\\.0\\.1");
        env.setActiveProfiles("prod");
        return env;
    }
    static String refused(MockEnvironment env) {
        return assertThrows(IllegalStateException.class, () -> ProductionGuard.check(env)).getMessage();
    }

    @Test void completeProductionConfigurationStarts() {
        assertDoesNotThrow(() -> ProductionGuard.check(valid()));
    }
    @Test void originMustBeSetAndHttps() {
        assertTrue(refused(valid().withProperty("videoops.public.origin", "http://videoops.example.com")).contains("must be https"));
        assertTrue(refused(valid().withProperty("videoops.public.origin", "http://localhost:8080")).contains("must be https"));
        assertTrue(refused(valid().withProperty("videoops.public.origin", "")).contains("VIDEOOPS_PUBLIC_ORIGIN"));
        assertTrue(refused(valid().withProperty("videoops.public.origin", "https://videoops.example.com/")).contains("VIDEOOPS_PUBLIC_ORIGIN"));
    }
    @Test void everyProtectionMustBeOn() {
        for (String key : new String[] {"videoops.auth.enabled", "videoops.auth.google.enabled", "videoops.auth.sessions.enabled",
                "videoops.ownership.enabled", "videoops.quota.enabled"}) {
            assertTrue(refused(valid().withProperty(key, "false")).contains(key + " must be true"), key);
        }
    }
    @Test void developmentSwitchesMustBeOff() {
        for (String key : new String[] {"videoops.deployment.local-container", "videoops.recovery.enabled",
                "videoops.dispatch.manual.enabled", "videoops.storage.download.enabled", "videoops.jobs.query.enabled",
                "videoops.worker.polling.enabled"}) {
            assertTrue(refused(valid().withProperty(key, "true")).contains(key + " must be false"), key);
        }
    }
    @Test void secretsMustBePresent() {
        assertTrue(refused(valid().withProperty("videoops.auth.google.client-id", "")).contains("GOOGLE_CLIENT_ID"));
        assertTrue(refused(valid().withProperty("videoops.auth.jwt-secret-base64", " ")).contains("VIDEOOPS_JWT_SECRET_BASE64"));
    }
    @Test void realClientAddressMustComeFromTheTrustedProxy() {
        assertTrue(refused(valid().withProperty("server.forward-headers-strategy", "none")).contains("must be native"));
        assertTrue(refused(valid().withProperty("server.forward-headers-strategy", "framework")).contains("must be native"));
        assertTrue(refused(valid().withProperty("server.tomcat.remoteip.internal-proxies", "")).contains("internal-proxies"));
    }
    @Test void prodCannotBeCombinedWithLocalOrWorker() {
        var local = valid();
        local.setActiveProfiles("prod", "local");
        assertTrue(refused(local).contains("local profile"));
        var worker = valid();
        worker.setActiveProfiles("prod", "worker");
        assertTrue(refused(worker).contains("worker profile only"));
    }
    @Test void everyProblemIsListedAtOnce() {
        var env = new MockEnvironment();
        env.setActiveProfiles("prod");
        String message = refused(env);
        assertTrue(message.contains("VIDEOOPS_PUBLIC_ORIGIN") && message.contains("videoops.quota.enabled must be true")
            && message.contains("GOOGLE_CLIENT_ID"), message);
    }
}