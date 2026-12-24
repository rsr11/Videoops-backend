package videoops_api.auth;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class SessionCookieTest {
    static AuthSessionService.SessionGrant grant() {
        return new AuthSessionService.SessionGrant(null, "refresh-value", Instant.now().plusSeconds(3600));
    }

    @Test void localRefreshCookieHasNoSecureFlag() {
        String raw = AuthSessionController.cookie(grant(), false).toString();
        assertTrue(raw.startsWith("videoops_refresh=refresh-value"), raw);
        assertTrue(raw.contains("HttpOnly") && raw.contains("SameSite=Strict") && raw.contains("Path=/api/v1/auth"), raw);
        assertFalse(raw.contains("Secure"), raw);
    }
    @Test void productionRefreshCookieIsSecureAndKeepsTheOtherFlags() {
        String raw = AuthSessionController.cookie(grant(), true).toString();
        assertTrue(raw.contains("Secure") && raw.contains("HttpOnly") && raw.contains("SameSite=Strict")
            && raw.contains("Path=/api/v1/auth"), raw);
    }
    @Test void clearingUsesTheSameFlags() {
        String local = AuthSessionController.clear(false).toString(), prod = AuthSessionController.clear(true).toString();
        assertTrue(local.contains("Max-Age=0") && !local.contains("Secure"), local);
        assertTrue(prod.contains("Max-Age=0") && prod.contains("Secure") && prod.contains("Path=/api/v1/auth"), prod);
    }
}