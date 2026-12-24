package videoops_api.plan;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import videoops_api.workspace.OwnedStorageService;

import static org.junit.jupiter.api.Assertions.*;

class PlanCatalogTest {
    @Test void defaultsMatchTheBetaPlanTable() {
        var plans = new PlanCatalog(new MockEnvironment());
        assertEquals(new PlanLimits(30, 5, 5, 120, OwnedStorageService.MAX_BYTES, 7), plans.limits(Plan.FREE));
        assertEquals(new PlanLimits(300, 50, 50, 300, OwnedStorageService.MAX_BYTES, 30), plans.limits(Plan.PRO));
        assertEquals(new PlanLimits(1500, 200, 200, 600, OwnedStorageService.MAX_BYTES, 90), plans.limits(Plan.AGENCY));
        assertEquals(plans.limits(Plan.FREE), plans.limits(null));
    }
    @Test void everyValueCanBeOverridden() {
        var env = new MockEnvironment()
            .withProperty("videoops.plans.free.monthly-jobs", "100").withProperty("videoops.plans.free.daily-jobs", "10")
            .withProperty("videoops.plans.free.active-jobs", "3").withProperty("videoops.plans.free.max-video-seconds", "60")
            .withProperty("videoops.plans.free.max-upload-bytes", "1000").withProperty("videoops.plans.free.retention-days", "2");
        assertEquals(new PlanLimits(100, 10, 3, 60, 1000, 2), new PlanCatalog(env).limits(Plan.FREE));
    }
    @Test void invalidValuesStopStartup() {
        assertThrows(IllegalStateException.class, () -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.free.daily-jobs", "0")));
        assertThrows(IllegalStateException.class, () -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.pro.max-upload-bytes", String.valueOf(OwnedStorageService.MAX_BYTES + 1))));
        assertThrows(IllegalStateException.class, () -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.agency.max-video-seconds", "3601")));
        assertThrows(IllegalStateException.class, () -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.free.retention-days", "0")));
    }
    @Test void everyPlanCanQueueItsWholeDailyAllowance() {
        var plans = new PlanCatalog(new MockEnvironment());
        for (Plan plan : Plan.values()) {
            assertEquals(plans.limits(plan).dailyJobs(), plans.limits(plan).activeJobs(), plan.name());
        }
    }
    @Test void activeLimitCannotExceedTheDailyLimit() {
        assertThrows(IllegalStateException.class, () -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.free.active-jobs", "6")));
        assertDoesNotThrow(() -> new PlanCatalog(new MockEnvironment()
            .withProperty("videoops.plans.free.active-jobs", "2")));
    }
    @Test void unknownStoredPlanFallsBackToFree() {
        assertEquals(Plan.FREE, Plan.fromStored(null));
        assertEquals(Plan.FREE, Plan.fromStored("ENTERPRISE"));
        assertEquals(Plan.PRO, Plan.fromStored("PRO"));
    }
}