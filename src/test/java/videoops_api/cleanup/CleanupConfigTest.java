package videoops_api.cleanup;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CleanupConfigTest {
    @Test void localhostIsAllowed() {
        assertDoesNotThrow(() -> CleanupConfig.requireSafeDeployment("127.0.0.1", false, false, true, true, true));
    }
    @Test void localContainerIsAllowed() {
        assertDoesNotThrow(() -> CleanupConfig.requireSafeDeployment("0.0.0.0", true, false, true, true, true));
    }
    @Test void anyAddressWithoutContainerFlagIsRefused() {
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("0.0.0.0", false, false, true, true, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("", false, false, true, true, true));
    }
    @Test void containerFlagDoesNotAllowOtherAddresses() {
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("10.0.0.5", true, false, true, true, true));
    }
    @Test void authOwnershipAndQuotaAreRequired() {
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("127.0.0.1", false, false, false, true, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("0.0.0.0", true, false, true, false, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("0.0.0.0", true, false, true, true, false));
    }
    @Test void productionRunsOnAnyAddressButStillNeedsEveryProtection() {
        assertDoesNotThrow(() -> CleanupConfig.requireSafeDeployment("", false, true, true, true, true));
        assertDoesNotThrow(() -> CleanupConfig.requireSafeDeployment("0.0.0.0", false, true, true, true, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("", false, true, false, true, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("", false, true, true, false, true));
        assertThrows(IllegalStateException.class, () -> CleanupConfig.requireSafeDeployment("", false, true, true, true, false));
    }
}