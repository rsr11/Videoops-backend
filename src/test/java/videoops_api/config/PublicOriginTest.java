package videoops_api.config;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.*;

class PublicOriginTest {
    @Test void localDefaultKeepsCookiesWithoutSecure() {
        var origin = new PublicOrigin(PublicOrigin.LOCAL);
        assertEquals("http://localhost:8080", origin.value());
        assertFalse(origin.secureCookies());
        assertDoesNotThrow(() -> origin.check("http://localhost:8080", "x"));
    }
    @Test void httpsOriginTurnsOnSecureCookies() {
        var origin = new PublicOrigin("https://videoops.example.com");
        assertTrue(origin.secureCookies());
        assertDoesNotThrow(() -> origin.check("https://videoops.example.com", "x"));
        assertTrue(new PublicOrigin("https://app.example.com:8443").secureCookies());
    }
    @Test void onlyTheExactOriginIsAccepted() {
        var origin = new PublicOrigin("https://videoops.example.com");
        for (String other : new String[] {null, "", "http://videoops.example.com", "https://videoops.example.com/",
                "https://evil.example.com", "https://videoops.example.com.evil.com", "http://localhost:8080", "null"}) {
            var error = assertThrows(ResponseStatusException.class, () -> origin.check(other, "Invalid sign-in origin"));
            assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
        }
    }
    @Test void malformedSettingsStopStartup() {
        for (String bad : new String[] {null, "", " ", "videoops.example.com", "https://videoops.example.com/",
                "https://videoops.example.com/app", "https://VideoOps.example.com", "HTTPS://videoops.example.com",
                "https://videoops.example.com:443", "http://localhost:80", "ftp://videoops.example.com",
                "https://user@videoops.example.com", "https://videoops.example.com?x=1", "https://videoops.example.com#x",
                "https://exa mple.com"}) {
            assertThrows(IllegalStateException.class, () -> new PublicOrigin(bad), String.valueOf(bad));
        }
    }
}