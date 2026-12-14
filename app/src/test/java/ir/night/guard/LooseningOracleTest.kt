package ir.night.guard

import java.time.*
import java.util.Random
import org.junit.Assert.*
import org.junit.Test

/**
 * Brute-force 10,080-minute weekly oracle and property-based tests for WeeklyCoverage,
 * Loosening (single-plan, multi-plan union, lock hours, and applySettingsOp), and PlanEngine invariants.
 */
class LooseningOracleTest {
    private val allDays = DayOfWeek.values()
    private val samplePackages = listOf("pkg.a", "pkg.b", "pkg.c")
    // Reference Monday 00:00 in Tehran time (no DST in Iran since 2022).
    private val refMonday = LocalDate.of(2026, 12, 7)

    private fun minuteToInstant(minuteOfWeek: Int): Instant {
        val day = minuteOfWeek / 1440
        val mod = minuteOfWeek % 1440
        return refMonday.plusDays(day.toLong())
            .atTime(mod / 60, mod % 60)
            .atZone(PolicyClock.zone)
            .toInstant()
    }

    /** Brute-force ground truth: is [plan] active at minute [m] of the week (0..10079)? */
    private fun oraclePlanActive(plan: Plan, m: Int): Boolean {
        if (!plan.enabled) return false
        val startMin = plan.startTime.hour * 60 + plan.startTime.minute
        val endMin = plan.endTime.hour * 60 + plan.endTime.minute
        val span = (endMin - startMin + 1440) % 1440
        for (day in plan.days) {
            val base = (day.value - 1) * 1440 + startMin
            val dist = (m - base + 10_080) % 10_080
            if (dist < span) return true
        }
        return false
    }

    /** Brute-force ground truth: is [plan] in guard OR active at minute [m] of the week? */
    private fun oraclePlanProtected(plan: Plan, m: Int): Boolean {
        if (!plan.enabled) return false
        val startMin = plan.startTime.hour * 60 + plan.startTime.minute
        val endMin = plan.endTime.hour * 60 + plan.endTime.minute
        val span = (endMin - startMin + 1440) % 1440
        val guard = plan.guardMinutes
        for (day in plan.days) {
            val base = ((day.value - 1) * 1440 + startMin - guard + 10_080) % 10_080
            val dist = (m - base + 10_080) % 10_080
            if (dist < guard + span) return true
        }
        return false
    }

    private fun randomTime(rng: Random): LocalTime =
        LocalTime.of(rng.nextInt(24), rng.nextInt(4) * 15)

    private fun randomPlan(rng: Random, id: String, forceStrict: Boolean = true): Plan {
        val start = randomTime(rng)
        var end = randomTime(rng)
        if (end == start) end = start.plusMinutes(30)
        val days = allDays.filter { rng.nextBoolean() }.toSet().ifEmpty { setOf(allDays[rng.nextInt(7)]) }
        val isApp = rng.nextBoolean()
        val pkgs = if (isApp) {
            samplePackages.filter { rng.nextBoolean() }.toSet().ifEmpty { setOf(samplePackages[rng.nextInt(3)]) }
        } else emptySet()
        val strict = if (forceStrict) true else rng.nextBoolean()
        val guard = if (strict) 30 + rng.nextInt(7) * 15 else rng.nextInt(9) * 15
        return Plan(
            id = id,
            name = "طرح-$id",
            type = if (isApp) PlanType.APP_LOCK else PlanType.PHONE_LOCK,
            enabled = true,
            startTime = start,
            endTime = end,
            days = days,
            strict = strict,
            guardMinutes = guard.coerceAtMost(120),
            packages = pkgs,
            muteMessages = rng.nextBoolean()
        )
    }

    @Test
    fun dailyWindowCoversMatchesMinuteOracle() {
        val rng = Random(42L)
        // Explicit midnight-crossing case that conservative comparison previously rejected:
        // 23:00-05:00 every day covers 00:00-05:00 every day!
        assertTrue(
            Loosening.windowCovers(
                LocalTime.of(23, 0), LocalTime.of(5, 0),
                LocalTime.of(0, 0), LocalTime.of(5, 0)
            )
        )
        assertFalse(
            Loosening.windowCovers(
                LocalTime.of(23, 30), LocalTime.of(5, 0),
                LocalTime.of(23, 0), LocalTime.of(5, 0)
            )
        )

        repeat(400) {
            val s1 = randomTime(rng)
            val e1 = randomTime(rng).let { if (it == s1) s1.plusMinutes(15) else it }
            val s2 = randomTime(rng)
            val e2 = randomTime(rng).let { if (it == s2) s2.plusMinutes(15) else it }
            val oldP = Plan("o", "o", startTime = s1, endTime = e1, guardMinutes = LOCK_HOURS_GUARD_MINUTES)
            val newP = Plan("n", "n", startTime = s2, endTime = e2, guardMinutes = LOCK_HOURS_GUARD_MINUTES)

            var oracleCovers = true
            for (m in 0 until 1440) {
                if (oraclePlanActive(oldP, m) && !oraclePlanActive(newP, m)) {
                    oracleCovers = false; break
                }
                if (oraclePlanProtected(oldP, m) && !oraclePlanProtected(newP, m)) {
                    oracleCovers = false; break
                }
            }
            assertEquals(
                "Mismatch for old=$s1..$e1 new=$s2..$e2",
                oracleCovers,
                Loosening.windowCovers(s2, e2, s1, e1)
            )
        }
    }

    @Test
    fun singlePlanCoversMatches10080MinuteOracle() {
        val rng = Random(1337L)
        // Explicit cross-day case: Friday 23:00-05:00 covers Saturday 00:00-05:00.
        val satEarly = Plan(
            "a", "a", startTime = LocalTime.of(0, 0), endTime = LocalTime.of(5, 0),
            days = setOf(DayOfWeek.SATURDAY), strict = true, guardMinutes = 30
        )
        val friNight = satEarly.copy(
            startTime = LocalTime.of(23, 0), endTime = LocalTime.of(5, 0),
            days = setOf(DayOfWeek.FRIDAY), guardMinutes = 30
        )
        assertTrue(Loosening.planCovers(friNight, satEarly))
        // Saturday 23:00-05:00 covers Sunday early morning, NOT Saturday early morning.
        val satNight = satEarly.copy(startTime = LocalTime.of(23, 0), endTime = LocalTime.of(5, 0))
        assertFalse(Loosening.planCovers(satNight, satEarly))

        repeat(400) { idx ->
            val oldPlan = randomPlan(rng, "old$idx")
            val newPlan = if (rng.nextInt(4) == 0) {
                // Perturb oldPlan slightly to produce many true-positive near-coverage cases.
                oldPlan.copy(
                    startTime = oldPlan.startTime.minusMinutes((rng.nextInt(5) - 1) * 30L),
                    endTime = oldPlan.endTime.plusMinutes((rng.nextInt(5) - 1) * 30L),
                    guardMinutes = (oldPlan.guardMinutes + (rng.nextInt(3) - 1) * 15).coerceIn(30, 120),
                    muteMessages = if (rng.nextBoolean()) true else oldPlan.muteMessages
                ).let { if (it.startTime == it.endTime) it.copy(endTime = it.startTime.plusHours(1)) else it }
            } else {
                randomPlan(rng, "new$idx")
            }

            var oracleCovers = (!oldPlan.muteMessages || newPlan.muteMessages) &&
                (newPlan.type == PlanType.PHONE_LOCK ||
                    (oldPlan.type == PlanType.APP_LOCK && newPlan.packages.containsAll(oldPlan.packages)))
            if (oracleCovers) {
                for (m in 0 until 10_080) {
                    if (oraclePlanActive(oldPlan, m) && !oraclePlanActive(newPlan, m)) {
                        oracleCovers = false; break
                    }
                    if (oraclePlanProtected(oldPlan, m) && !oraclePlanProtected(newPlan, m)) {
                        oracleCovers = false; break
                    }
                }
            }
            assertEquals(
                "planCovers mismatch #$idx old=$oldPlan new=$newPlan",
                oracleCovers,
                Loosening.planCovers(newPlan, oldPlan)
            )
        }
    }

    @Test
    fun multiPlanUnionCoverageMatches10080MinuteOracle() {
        val rng = Random(2026L)
        // Explicit redundant-plan deletion case: deleting narrow Plan A when Plan B covers it is NOT loosening!
        val narrow = Plan(
            "narrow", "باریک", PlanType.PHONE_LOCK, true,
            LocalTime.of(23, 0), LocalTime.of(5, 0), setOf(DayOfWeek.SATURDAY), true, 30, muteMessages = true
        )
        val wide = Plan(
            "wide", "وسیع", PlanType.PHONE_LOCK, true,
            LocalTime.of(22, 0), LocalTime.of(6, 0), DayOfWeek.values().toSet(), true, 30, muteMessages = true
        )
        assertFalse(Loosening.planChangeNeedsDelay(listOf(narrow, wide), ProtectionSettings(true), narrow, null))
        // If wide does NOT mute messages while narrow does, deleting narrow IS loosening!
        val wideNoMute = wide.copy(muteMessages = false)
        assertTrue(Loosening.planChangeNeedsDelay(listOf(narrow, wideNoMute), ProtectionSettings(true), narrow, null))

        repeat(200) { idx ->
            val count = 1 + rng.nextInt(3)
            val oldPlans = List(count) { i -> randomPlan(rng, "p$i", forceStrict = true) }
            val newPlans = if (rng.nextBoolean()) {
                // Delete one plan (testing redundancy vs real loss)
                oldPlans.drop(1)
            } else {
                // Modify first plan
                listOf(
                    oldPlans.first().copy(
                        startTime = oldPlans.first().startTime.minusMinutes((rng.nextInt(3) - 1) * 30L),
                        endTime = oldPlans.first().endTime.plusMinutes((rng.nextInt(3) - 1) * 30L)
                    ).let { if (it.startTime == it.endTime) it.copy(endTime = it.startTime.plusHours(1)) else it }
                ) + oldPlans.drop(1)
            }

            fun oracleCoversAll(): Boolean {
                if (newPlans.none { it.enabled && it.strict }) return false
                for (m in 0 until 10_080) {
                    val oldAnyAct = oldPlans.any { oraclePlanActive(it, m) }
                    val newAnyAct = newPlans.any { oraclePlanActive(it, m) }
                    if (oldAnyAct && !newAnyAct) return false

                    val oldAnyProt = oldPlans.any { oraclePlanProtected(it, m) }
                    val newAnyProt = newPlans.any { oraclePlanProtected(it, m) }
                    if (oldAnyProt && !newAnyProt) return false

                    val oldPhoneAct = oldPlans.any { it.type == PlanType.PHONE_LOCK && oraclePlanActive(it, m) }
                    val newPhoneAct = newPlans.any { it.type == PlanType.PHONE_LOCK && oraclePlanActive(it, m) }
                    if (oldPhoneAct && !newPhoneAct) return false

                    val oldPhoneProt = oldPlans.any { it.type == PlanType.PHONE_LOCK && oraclePlanProtected(it, m) }
                    val newPhoneProt = newPlans.any { it.type == PlanType.PHONE_LOCK && oraclePlanProtected(it, m) }
                    if (oldPhoneProt && !newPhoneProt) return false

                    val oldMute = oldPlans.any { it.muteMessages && oraclePlanActive(it, m) }
                    val newMute = newPlans.any { it.muteMessages && oraclePlanActive(it, m) }
                    if (oldMute && !newMute) return false

                    for (pkg in samplePackages) {
                        val oldPkgAct = oldPlans.any {
                            (it.type == PlanType.PHONE_LOCK || pkg in it.packages) && oraclePlanActive(it, m)
                        }
                        val newPkgAct = newPlans.any {
                            (it.type == PlanType.PHONE_LOCK || pkg in it.packages) && oraclePlanActive(it, m)
                        }
                        if (oldPkgAct && !newPkgAct) return false

                        val oldPkgProt = oldPlans.any {
                            (it.type == PlanType.PHONE_LOCK || pkg in it.packages) && oraclePlanProtected(it, m)
                        }
                        val newPkgProt = newPlans.any {
                            (it.type == PlanType.PHONE_LOCK || pkg in it.packages) && oraclePlanProtected(it, m)
                        }
                        if (oldPkgProt && !newPkgProt) return false
                    }
                }
                return true
            }

            assertEquals(
                "strictPlansCover mismatch #$idx",
                oracleCoversAll(),
                Loosening.strictPlansCover(newPlans, oldPlans)
            )
        }
    }

    @Test
    fun applySettingsOpNeverUndoesLaterTightening() {
        val rng = Random(99L)
        repeat(200) {
            val base = ProtectionSettings(
                masterEnabled = true,
                lockHoursStart = LocalTime.of(23, 0),
                lockHoursEnd = LocalTime.of(5, 0),
                rejectCalls = rng.nextBoolean(),
                muteMessages = rng.nextBoolean(),
                allowRepeatedCalls = rng.nextBoolean()
            )
            // User requests a loosening target
            val target = ProtectionSettings(
                masterEnabled = rng.nextBoolean(),
                lockHoursStart = LocalTime.of(23, 30),
                lockHoursEnd = LocalTime.of(4, 30),
                rejectCalls = false,
                muteMessages = false,
                allowRepeatedCalls = true
            )
            // Meanwhile, before due time, user tightens some fields in current:
            val current = base.copy(
                lockHoursStart = if (rng.nextBoolean()) LocalTime.of(22, 0) else base.lockHoursStart,
                rejectCalls = if (rng.nextBoolean()) true else base.rejectCalls,
                muteMessages = if (rng.nextBoolean()) true else base.muteMessages,
                allowRepeatedCalls = if (rng.nextBoolean()) false else base.allowRepeatedCalls
            )
            val applied = Loosening.applySettingsOp(current, base, target) ?: return@repeat
            // If current tightened lockHours (differing from base), applySettingsOp MUST preserve current's lockHours.
            if (current.lockHoursStart != base.lockHoursStart) {
                assertEquals(current.lockHoursStart, applied.lockHoursStart)
            }
            if (current.rejectCalls != base.rejectCalls) {
                assertEquals(current.rejectCalls, applied.rejectCalls)
            }
            if (current.muteMessages != base.muteMessages) {
                assertEquals(current.muteMessages, applied.muteMessages)
            }
            if (current.allowRepeatedCalls != base.allowRepeatedCalls) {
                assertEquals(current.allowRepeatedCalls, applied.allowRepeatedCalls)
            }
        }
    }

    @Test
    fun planEngineNextBoundaryAndReleaseInvariantsHold() {
        val rng = Random(777L)
        val settings = ProtectionSettings(masterEnabled = true, muteMessages = true)
        repeat(150) {
            val plans = List(1 + rng.nextInt(4)) { i -> randomPlan(rng, "inv$i", forceStrict = false) }
            val now = minuteToInstant(rng.nextInt(10_080)).plusSeconds(rng.nextInt(60).toLong())
            val snap = PlanEngine.evaluate(plans, settings, now)
            val boundary = snap.nextBoundary
            if (boundary != null) {
                assertTrue("nextBoundary must be strictly after now", boundary > now)
                val gapSec = Duration.between(now, boundary).seconds
                if (gapSec >= 2) {
                    // Sample 3 interior points strictly between now and nextBoundary: no state may change!
                    for (frac in listOf(0.25, 0.5, 0.9)) {
                        val probe = now.plusSeconds((gapSec * frac).toLong().coerceIn(1L, gapSec - 1))
                        val mid = PlanEngine.evaluate(plans, settings, probe)
                        assertEquals(snap.planStates, mid.planStates)
                        assertEquals(snap.lockHoursActive, mid.lockHoursActive)
                        assertEquals(snap.lockHoursGuardActive, mid.lockHoursGuardActive)
                        assertEquals(snap.muteMessagesActive, mid.muteMessagesActive)
                        assertEquals(snap.sensitiveProtectionActive, mid.sensitiveProtectionActive)
                    }
                }
            }
            // release(pkg) invariant: covers every currently active occurrence covering pkg (unless continuous >= 7d).
            for (pkg in samplePackages) {
                val activeForPkg = snap.occurrences.filter {
                    it.start <= now && now < it.end &&
                        (it.plan.type == PlanType.PHONE_LOCK || pkg in it.plan.packages)
                }
                if (activeForPkg.isNotEmpty()) {
                    val rel = snap.release(pkg)
                    if (rel != null) {
                        for (occ in activeForPkg) {
                            assertTrue("release($pkg)=$rel must be >= occ.end=${occ.end}", rel >= occ.end)
                        }
                    }
                }
            }
        }
    }
}
