package ir.night.guard

import java.time.*

object PolicyClock { val zone: ZoneId = ZoneId.of("Asia/Tehran") }

enum class PlanType { PHONE_LOCK, APP_LOCK }
enum class PlanState { OFF, SCHEDULED, GUARD, ACTIVE }
enum class FocusDisplay { NORMAL, OVERLAY, LOCK_SCREEN }

data class Plan(
    val id: String,
    val name: String,
    val type: PlanType = PlanType.PHONE_LOCK,
    val enabled: Boolean = true,
    val startTime: LocalTime = LocalTime.of(23, 0),
    val endTime: LocalTime = LocalTime.of(5, 0),
    val days: Set<DayOfWeek> = DayOfWeek.values().toSet(),
    val strict: Boolean = true,
    val guardMinutes: Int = 30,
    val packages: Set<String> = emptySet()
) {
    fun validate() {
        require(id.isNotBlank() && name.isNotBlank()) { "نام طرح را بنویس." }
        require(days.isNotEmpty()) { "حداقل یک روز انتخاب کن." }
        require(guardMinutes in 0..120) { "گارد باید بین ۰ و ۱۲۰ دقیقه باشد." }
        require(startTime != endTime) { "شروع و پایان باید متفاوت باشند." }
        require((type == PlanType.APP_LOCK) == packages.isNotEmpty() &&
            packages.all { it.isNotBlank() && it.none(Char::isWhitespace) }) { "برنامه‌های طرح را بررسی کن." }
    }
}

data class ProtectionSettings(
    val masterEnabled: Boolean = false,
    val lockHoursStart: LocalTime = LocalTime.of(23, 0),
    val lockHoursEnd: LocalTime = LocalTime.of(5, 0),
    val rejectCalls: Boolean = false,
    val muteMessages: Boolean = false
)

data class PlanOccurrence(val plan: Plan, val guardStart: Instant, val start: Instant, val end: Instant)
data class ProtectionSnapshot(
    val now: Instant,
    val settings: ProtectionSettings,
    val planStates: Map<String, PlanState>,
    val occurrences: List<PlanOccurrence>,
    val activePlans: List<Plan>,
    val timerRemainingMillis: Long,
    val lockHoursActive: Boolean,
    val nextBoundary: Instant?,
    val clockSuspect: Boolean,
    /** User decision 2026-12-12: any enabled strict plan, even only SCHEDULED or in GUARD. */
    val strictEnabled: Boolean = false
) {
    val nextStarts by lazy { occurrences.asSequence().filter { it.start > now }
        .distinctBy { it.plan.id }.associateBy { it.plan.id } }
    val nextPlan get() = nextStarts.values.firstOrNull()
    val timerActive = timerRemainingMillis > 0
    val running = timerActive || activePlans.isNotEmpty()
    val monitor get() = running || nextPlan != null
    val canDisableMaster = !running && PlanState.GUARD !in planStates.values
    val phoneLockActive = timerActive || activePlans.any { it.type == PlanType.PHONE_LOCK }
    val strictPhoneLockActive = timerActive || activePlans.any { it.type == PlanType.PHONE_LOCK && it.strict }
    val strictFocusActive = timerActive || activePlans.any { it.strict }
    /** User decision 2026-12-12: sensitive protection is on whenever a strict plan is
        enabled (even only SCHEDULED or in GUARD), the one-shot timer runs, or global
        lock hours are on. Lock hours already follow the master switch (see PlanEngine.evaluate). */
    val sensitiveProtectionActive = strictEnabled || timerActive || lockHoursActive
    val blockedPackages = activePlans.flatMap { it.packages }.toSet()
    fun canEditPlan(id: String) = !timerActive && when (planStates[id]) {
        PlanState.ACTIVE, PlanState.GUARD -> false
        else -> true
    }

    fun display(pkg: String?, exempt: Boolean) = when {
        // Sensitive packages are never exempt while sensitive protection is on, even if
        // an exemption cache still lists them (brief §10).
        sensitiveProtectionActive && pkg in PlanEngine.SENSITIVE_BLOCKED_PACKAGES -> FocusDisplay.LOCK_SCREEN
        exempt -> FocusDisplay.NORMAL
        strictPhoneLockActive -> FocusDisplay.LOCK_SCREEN
        phoneLockActive || pkg in blockedPackages -> FocusDisplay.OVERLAY
        else -> FocusDisplay.NORMAL
    }

    // Include consecutive future occurrences that extend this exact restriction.
    fun release(pkg: String? = null): Instant? {
        var until = now.plusMillis(timerRemainingMillis)
        for (o in occurrences) {
            if (o.start > until) break
            if (o.plan.type == PlanType.PHONE_LOCK || pkg in o.plan.packages) until = maxOf(until, o.end)
        }
        return until.takeIf { it > now && it < now.plus(Duration.ofDays(7)) }
    }
}

object PlanEngine {
    /**
     * Packages blocked whenever sensitive protection is active (brief §10): the whole
     * system Settings app, the whole Play Store, and package installers. Detection is
     * package-name only because canRetrieveWindowContent stays false; this is
     * best-effort, not OS-level enforcement (see docs/SECURITY.md).
     */
    val SENSITIVE_BLOCKED_PACKAGES = setOf(
        "com.android.settings",
        "com.android.vending",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller"
    )

    fun evaluate(plans: List<Plan>, settings: ProtectionSettings, now: Instant,
                 timerRemainingMillis: Long = 0, clockSuspect: Boolean = false): ProtectionSnapshot {
        val today = now.atZone(PolicyClock.zone).toLocalDate()
        val states = linkedMapOf<String, PlanState>()
        val occurrences = mutableListOf<PlanOccurrence>()
        var boundary: Instant? = null
        fun consider(time: Instant) {
            if (time > now && time < (boundary ?: Instant.MAX)) boundary = time
        }
        if (timerRemainingMillis > 0) consider(now.plusMillis(timerRemainingMillis))
        fun at(day: LocalDate, time: LocalTime) = day.atTime(time).atZone(PolicyClock.zone).toInstant()
        var lockHours = false
        if (settings.masterEnabled) {
            for (offset in -1L..1L) {
                val day = today.plusDays(offset)
                val start = at(day, settings.lockHoursStart)
                val end = at(if (settings.lockHoursEnd < settings.lockHoursStart) day.plusDays(1) else day,
                    settings.lockHoursEnd)
                if (start <= now && now < end) lockHours = true
                consider(start)
                consider(end)
            }
        }
        for (plan in plans) {
            if (!settings.masterEnabled || !plan.enabled) {
                states[plan.id] = PlanState.OFF
                continue
            }
            var state = PlanState.SCHEDULED
            for (offset in -1L..7L) {
                val day = today.plusDays(offset)
                if (day.dayOfWeek !in plan.days) continue
                val start = at(day, plan.startTime)
                val end = at(if (plan.endTime < plan.startTime) day.plusDays(1) else day, plan.endTime)
                if (end <= now) continue
                val guard = start.minusSeconds(plan.guardMinutes * 60L)
                occurrences.add(PlanOccurrence(plan, guard, start, end))
                consider(guard)
                consider(start)
                consider(end)
                if (start <= now) state = PlanState.ACTIVE
                else if (guard <= now && state != PlanState.ACTIVE) state = PlanState.GUARD
            }
            states[plan.id] = state
        }
        occurrences.sortBy { it.start }
        val strictEnabled = settings.masterEnabled && plans.any { it.enabled && it.strict }
        return ProtectionSnapshot(now, settings, states, occurrences,
            plans.filter { states[it.id] == PlanState.ACTIVE }, timerRemainingMillis,
            lockHours, boundary, clockSuspect, strictEnabled)
    }
}
