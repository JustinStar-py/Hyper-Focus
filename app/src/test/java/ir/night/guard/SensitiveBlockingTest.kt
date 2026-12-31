package ir.night.guard

import java.time.*
import org.junit.Assert.*
import org.junit.Test

/** Brief §10: sensitive protection blocks Settings, Play Store and installers. */
class SensitiveBlockingTest {
    private val night = Plan("sleep", "خواب", days = setOf(DayOfWeek.SATURDAY))
    private fun time(hm: String, day: Long = 0) = LocalDate.of(2026, 12, 12).plusDays(day)
        .atTime(LocalTime.parse(hm)).atZone(PolicyClock.zone).toInstant()
    private fun state(hm: String, day: Long = 0, p: Plan = night,
                      settings: ProtectionSettings = ProtectionSettings(true), timer: Long = 0) =
        PlanEngine.evaluate(listOf(p), settings, time(hm, day), timer)

    @Test fun strictPlanBlocksSettingsPlayStoreAndInstallers() {
        val s = state("23:30")
        assertTrue(s.sensitiveProtectionActive)
        for (pkg in PlanEngine.SENSITIVE_BLOCKED_PACKAGES) {
            assertEquals(FocusDisplay.GO_HOME, s.display(pkg, false))
        }
        // Even a stale "exempt" flag must not let a sensitive package through.
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.settings", true))
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.vending", true))
    }

    @Test fun normalAppLockPlanDoesNotBlockSettings() {
        val dayPlan = night.copy(type = PlanType.APP_LOCK, packages = setOf("one"),
            strict = false, startTime = LocalTime.of(17, 0), endTime = LocalTime.of(20, 0))
        val s = PlanEngine.evaluate(listOf(dayPlan), ProtectionSettings(true), time("18:00"))
        assertFalse(s.phoneLockActive)
        assertFalse(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.NORMAL, s.display("com.android.settings", false))
        assertEquals(FocusDisplay.NORMAL, s.display("com.android.vending", false))
        assertEquals(FocusDisplay.OVERLAY, s.display("one", false))
    }

    @Test fun normalPhoneLockPlanOverlaysButDoesNotStrictLockSettings() {
        val dayPlan = night.copy(strict = false, startTime = LocalTime.of(17, 0), endTime = LocalTime.of(20, 0))
        val s = PlanEngine.evaluate(listOf(dayPlan), ProtectionSettings(true), time("18:00"))
        assertTrue(s.phoneLockActive)
        assertFalse(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.OVERLAY, s.display("com.android.settings", false))
        assertEquals(FocusDisplay.OVERLAY, s.display("com.android.vending", false))
    }

    @Test fun lockHoursAloneBlockSettings() {
        // Sunday 23:30: the Saturday-only night plan is off, but lock hours are on.
        val s = PlanEngine.evaluate(emptyList(), ProtectionSettings(true), time("23:30", 1))
        assertTrue(s.lockHoursActive)
        assertTrue(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.settings", false))
        assertEquals(FocusDisplay.NORMAL, s.display("com.example.reader", false))
    }

    @Test fun masterOffDisablesLockHoursBlocking() {
        val s = PlanEngine.evaluate(emptyList(), ProtectionSettings(false), time("23:30", 1))
        assertFalse(s.lockHoursActive)
        assertFalse(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.NORMAL, s.display("com.android.settings", false))
    }

    @Test fun timerBlocksSettingsEvenWithoutPlans() {
        val s = PlanEngine.evaluate(emptyList(), ProtectionSettings(true), time("12:00"), 600_000)
        assertTrue(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.vending", false))
    }

    @Test fun guardStrictPlanBlocksSettings() {
        val s = state("22:45")
        assertEquals(PlanState.GUARD, s.planStates["sleep"])
        assertTrue(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.settings", false))
    }

    @Test fun scheduledStrictPlanBlocksSettings() {
        val s = state("12:00")
        assertEquals(PlanState.SCHEDULED, s.planStates["sleep"])
        assertTrue(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.settings", false))
        assertEquals(FocusDisplay.NORMAL, s.display("com.example.reader", false))
    }

    @Test fun masterOffWithStrictPlanDoesNotBlockSettings() {
        val s = state("23:30", settings = ProtectionSettings(false))
        assertFalse(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.NORMAL, s.display("com.android.settings", false))
    }

    @Test fun strictAppLockPlanBlocksSettings() {
        val appPlan = night.copy(type = PlanType.APP_LOCK, packages = setOf("one"),
            startTime = LocalTime.of(17, 0), endTime = LocalTime.of(20, 0))
        val s = PlanEngine.evaluate(listOf(appPlan), ProtectionSettings(true), time("18:00"))
        assertTrue(s.strictFocusActive)
        assertFalse(s.strictPhoneLockActive)
        assertTrue(s.sensitiveProtectionActive)
        assertEquals(FocusDisplay.GO_HOME, s.display("com.android.settings", false))
        assertEquals(FocusDisplay.OVERLAY, s.display("one", false))
    }

    @Test fun permissionControllerIsNotStaticallyBlocked() {
        val s = state("12:00")
        assertTrue(s.sensitiveProtectionActive)
        assertFalse("com.android.permissioncontroller" in PlanEngine.SENSITIVE_BLOCKED_PACKAGES)
        assertFalse("com.google.android.permissioncontroller" in PlanEngine.SENSITIVE_BLOCKED_PACKAGES)
        assertEquals(FocusDisplay.NORMAL, s.display("com.android.permissioncontroller", false))
        assertEquals(FocusDisplay.NORMAL, s.display("com.google.android.permissioncontroller", false))
    }
}
