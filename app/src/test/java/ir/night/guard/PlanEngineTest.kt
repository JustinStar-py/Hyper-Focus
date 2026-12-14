package ir.night.guard

import java.time.*
import org.junit.Assert.*
import org.junit.Test

class PlanEngineTest {
    private val night = Plan("sleep", "خواب", days = setOf(DayOfWeek.SATURDAY))
    private fun time(hm: String, day: Long = 0) = LocalDate.of(2026, 12, 12).plusDays(day)
        .atTime(LocalTime.parse(hm)).atZone(PolicyClock.zone).toInstant()
    private fun state(hm: String, day: Long = 0, p: Plan = night) =
        PlanEngine.evaluate(listOf(p), ProtectionSettings(true), time(hm, day))

    @Test fun saturdayCrossesMidnight() {
        val before = state("22:29:59")
        assertTrue(before.canEditPlan("sleep"))
        assertEquals(time("22:30"), before.nextBoundary)
        val guard = state("22:30")
        assertFalse(guard.canDisableMaster)
        assertFalse(guard.canEditPlan("sleep"))
        assertTrue(guard.canEditPlan("other"))
        assertFalse(guard.phoneLockActive)
        assertEquals(time("23:00"), guard.nextBoundary)
        assertTrue(state("23:00").strictPhoneLockActive)
        assertTrue(state("04:59:59", 1).phoneLockActive)
        assertFalse(state("05:00", 1).phoneLockActive)
        assertFalse(state("23:00", 1).phoneLockActive)
        assertEquals(time("23:00", 7), state("23:00", 1).nextPlan?.start)
    }

    @Test fun guardCrossesMidnight() {
        val early = night.copy(startTime = LocalTime.of(0, 15), guardMinutes = 120)
        assertEquals(PlanState.GUARD, state("22:15", -1, early).planStates["sleep"])
        val beforeStart = state("00:14", p = early.copy(guardMinutes = 0))
        // 0.3.7: master stays locked inside lock hours (23:00–05:00) even though
        // this plan itself (guard 0) has not started yet.
        assertTrue(beforeStart.lockHoursActive)
        assertFalse(beforeStart.canDisableMaster)
        assertEquals(PlanState.ACTIVE, state("00:15", p = early.copy(guardMinutes = 0)).planStates["sleep"])
    }

    @Test fun overlappingAppsAndAdjacentIntervals() {
        val a = night.copy(type = PlanType.APP_LOCK, packages = setOf("one", "both"),
            startTime = LocalTime.of(17, 0), endTime = LocalTime.of(20, 0))
        val b = a.copy(id = "b", strict = false, packages = setOf("two", "both"),
            startTime = LocalTime.of(19, 0), endTime = LocalTime.of(21, 0))
        val c = b.copy(id = "c", startTime = b.endTime, endTime = LocalTime.of(22, 0))
        fun at(t: String) = PlanEngine.evaluate(listOf(b, a, c), ProtectionSettings(true), time(t))
        val s = at("19:30")
        assertEquals(setOf("one", "two", "both"), s.blockedPackages)
        assertEquals(time("22:00"), s.release("both"))
        assertEquals(time("20:00"), s.release("one"))
        assertTrue(s.strictFocusActive)
        assertFalse(s.strictPhoneLockActive)
        assertEquals(FocusDisplay.NORMAL, s.display("other", false))
        assertEquals(FocusDisplay.OVERLAY, s.display("both", false))
        assertFalse(at("20:00").strictFocusActive)
        assertTrue("both" in at("20:00").blockedPackages)
    }

    @Test fun masterDoesNotAffectTimerOrStoredSwitches() {
        val off = PlanEngine.evaluate(listOf(night), ProtectionSettings(), time("23:30"))
        assertNull(off.nextBoundary)
        assertFalse(off.lockHoursActive)
        assertTrue(state("23:30").lockHoursActive)
        assertTrue(night.enabled)
        val timer = PlanEngine.evaluate(listOf(night), off.settings, off.now, 1000)
        assertEquals(time("23:30:01"), timer.nextBoundary)
        assertEquals(FocusDisplay.LOCK_SCREEN, timer.display("reader", false))
        assertEquals(FocusDisplay.NORMAL, timer.display("dialer", true))
        assertFalse(timer.canEditPlan("other"))
        val overlap = PlanEngine.evaluate(listOf(night), ProtectionSettings(true), time("22:50"), 1800000)
        assertEquals(time("05:00", 1), overlap.release())
        assertTrue(state("23:20").phoneLockActive)
        assertEquals(FocusDisplay.OVERLAY, state("23:20", p = night.copy(strict = false)).display("reader", false))
    }

    @Test fun invalidPlans() {
        listOf(night.copy(name = ""), night.copy(days = emptySet()), night.copy(endTime = night.startTime),
            night.copy(guardMinutes = 121), night.copy(type = PlanType.APP_LOCK), night.copy(packages = setOf("app")))
            .forEach { assertThrows(IllegalArgumentException::class.java) { it.validate() } }
    }
}
