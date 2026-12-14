// Sonnet 5.5 — Hyper Focus 0.3.7 batch 1 (engine core), 2026-12-14 ~15:07 Tehran.
// Reconstructed from the LMArena page text; line breaks rebuilt from flattened
// code text (content verbatim). UNCOMPILED and UNTESTED.
// See OneShotTimer-037-batch1.kt in this directory for the full batch-1 notes
// (decisions, verification, batch-2 contract, LMArena limit). This file:
// PlanEngine.kt with LOOSENING_DELAY_HOURS = 6, STRICT_MIN_GUARD_MINUTES = 30,
// LOCK_HOURS_GUARD_MINUTES = 30, the Loosening object (coverage comparison,
// splitSettings, applyPlanOp/applySettingsOp), PendingChange (operations, not
// snapshots), and the new snapshot fields (lockHoursGuardActive, tamperLocked,
// lockWindowActive, canLoosenSettings, looseningWindowOpen, muteMessagesActive,
// pending). FocusDisplay.GO_HOME is NOT here (comes with the service batch).
// FEREYDOUN'S VERIFICATION: evaluate()'s new `pending` param has a default;
// canDisableMaster / canEditPlan / display / strictFocusActive / monitor all
// still exist (monitor's meaning changed — now includes
// sensitiveProtectionActive, used by GuardHeartbeat). Plan(...) construction in
// the app is only PlanEditorScreen.kt:46 with 2 positional args (id, name) —
// fine with the new 11th param (muteMessages, default true). HomeScreen's
// canDisableMaster label («در گارد یا هنگام اجرای طرح و تایمر...») is now
// incomplete (also false in lock hours / lock-hours guard / tamper) — the final
// UI batch must fix it, as Sonnet flagged.
package ir.night.guard

import java.time.*

/** Delay before a loosening change takes effect. All logic and UI text must derive from these. */
const val LOOSENING_DELAY_HOURS = 6
const val LOOSENING_DELAY_MS = LOOSENING_DELAY_HOURS * 3_600_000L
val LOOSENING_DELAY: Duration = Duration.ofMillis(LOOSENING_DELAY_MS)

/** A strict plan may not have a shorter guard than this. Enforced on save (and raised on load). */
const val STRICT_MIN_GUARD_MINUTES = 30

/** Lock hours get their own guard before they start. */
const val LOCK_HOURS_GUARD_MINUTES = 30

object PolicyClock { val zone: ZoneId = ZoneId.of("Asia/Tehran") }

enum class PlanType { PHONE_LOCK, APP_LOCK }
enum class PlanState { OFF, SCHEDULED, GUARD, ACTIVE }
/** GO_HOME = send HOME first, then lock (sensitive packages only). */
enum class FocusDisplay { NORMAL, OVERLAY, LOCK_SCREEN, GO_HOME }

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
    val packages: Set<String> = emptySet(),
    /** Per-plan switch. Only matters while the global muteMessages setting is on. */
    val muteMessages: Boolean = true
) {
    /** Structural validity. Also used when loading, so it must not contain product rules. */
    fun validate() {
        require(id.isNotBlank() && name.isNotBlank()) { "نام طرح را بنویس." }
        require(days.isNotEmpty()) { "حداقل یک روز انتخاب کن." }
        require(guardMinutes in 0..120) { "گارد باید بین ۰ و ۱۲۰ دقیقه باشد." }
        require(startTime != endTime) { "شروع و پایان باید متفاوت باشند." }
        require((type == PlanType.APP_LOCK) == packages.isNotEmpty() &&
            packages.all { it.isNotBlank() && it.none(Char::isWhitespace) }) { "برنامه‌های طرح را بررسی کن." }
    }

    /** Product rules applied when the user saves. */
    fun requireSavable() {
        validate()
        require(!strict || guardMinutes >= STRICT_MIN_GUARD_MINUTES) {
            "طرح سخت‌گیر باید گاردی دست‌کم $STRICT_MIN_GUARD_MINUTES دقیقه‌ای داشته باشد.".fa()
        }
    }

    /** Used when loading old data: raise instead of rejecting (rejecting would delete the plan). */
    fun withMinimumGuard(): Plan =
        if (strict && guardMinutes < STRICT_MIN_GUARD_MINUTES) copy(guardMinutes = STRICT_MIN_GUARD_MINUTES) else this
}

data class ProtectionSettings(
    val masterEnabled: Boolean = false,
    val lockHoursStart: LocalTime = LocalTime.of(23, 0),
    val lockHoursEnd: LocalTime = LocalTime.of(5, 0),
    val rejectCalls: Boolean = false,
    /** Feature switch. Covers lock hours, the one-shot timer, and plans whose own muteMessages is on. */
    val muteMessages: Boolean = false
)

data class PlanOccurrence(val plan: Plan, val guardStart: Instant, val start: Instant, val end: Instant)

/** A loosening change waiting for its delay. Operations (not a full copy) so later tightening is never undone. */
sealed class PendingChange {
    abstract val id: String
    abstract val deadline: DelayDeadline

    /** [target] == null means delete. Dropped as stale if the plan no longer equals [base]. */
    data class OfPlan(
        override val id: String,
        override val deadline: DelayDeadline,
        val base: Plan,
        val target: Plan?
    ) : PendingChange()

    /** Applied per field group, and only where the current value still equals [base]. */
    data class OfSettings(
        override val id: String,
        override val deadline: DelayDeadline,
        val base: ProtectionSettings,
        val target: ProtectionSettings
    ) : PendingChange()
}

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
    /** master on and at least one enabled strict plan, even if it is only SCHEDULED or in GUARD. */
    val strictEnabled: Boolean = false,
    /** The LOCK_HOURS_GUARD_MINUTES before lock hours start. */
    val lockHoursGuardActive: Boolean = false,
    val pending: List<PendingChange> = emptyList(),
    /** Plans were unreadable and none are loaded: scheduled plans are NOT enforced. Set by PolicyCoordinator. */
    val failOpenProblem: String? = null
) {
    val nextStarts by lazy { occurrences.asSequence().filter { it.start > now }
        .distinctBy { it.plan.id }.associateBy { it.plan.id } }
    val nextPlan get() = nextStarts.values.firstOrNull()
    val timerActive = timerRemainingMillis > 0
    val running = timerActive || activePlans.isNotEmpty()
    val guardActive get() = PlanState.GUARD in planStates.values

    /** Suspect clock while protection is on: editing and sensitive protection lock (fail closed). */
    val tamperLocked = clockSuspect && settings.masterEnabled

    /** Any period in which nothing may be loosened. */
    val lockWindowActive get() = running || guardActive || lockHoursActive || lockHoursGuardActive

    /** Loosening requests may be filed (and master switched off) only here. */
    val canLoosenSettings get() = !lockWindowActive && !tamperLocked
    val canDisableMaster get() = canLoosenSettings

    /** Pending loosening changes may take effect only here. */
    val looseningWindowOpen get() = !lockWindowActive && !clockSuspect

    val phoneLockActive = timerActive || activePlans.any { it.type == PlanType.PHONE_LOCK }
    val strictPhoneLockActive = timerActive || activePlans.any { it.type == PlanType.PHONE_LOCK && it.strict }
    val strictFocusActive = timerActive || activePlans.any { it.strict }

    /** Notification muting (zen). Does not depend on strictness. */
    val muteMessagesActive get() = settings.masterEnabled && settings.muteMessages &&
        (lockHoursActive || timerActive || activePlans.any { it.muteMessages })

    /** Settings / Play Store / installers are blocked. See PlanEngine.SENSITIVE_BLOCKED_PACKAGES. */
    val sensitiveProtectionActive =
        strictEnabled || timerActive || lockHoursActive || lockHoursGuardActive || tamperLocked

    /** The service should keep watching, otherwise sensitive protection has no effect. */
    val monitor get() = running || nextPlan != null || sensitiveProtectionActive

    val blockedPackages = activePlans.flatMap { it.packages }.toSet()

    fun canEditPlan(id: String) = !timerActive && !tamperLocked && when (planStates[id]) {
        PlanState.ACTIVE, PlanState.GUARD -> false
        else -> true
    }

    fun pendingFor(planId: String): PendingChange.OfPlan? =
        pending.filterIsInstance<PendingChange.OfPlan>().firstOrNull { it.base.id == planId }

    fun isSensitivePackage(pkg: String?) =
        sensitiveProtectionActive && pkg != null && pkg in PlanEngine.SENSITIVE_BLOCKED_PACKAGES

    fun display(pkg: String?, exempt: Boolean) = when {
        // Sensitive packages are never exempt while sensitive protection is on, even if
        // an exemption cache still lists them.
        isSensitivePackage(pkg) -> FocusDisplay.GO_HOME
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
     * Packages blocked whenever sensitive protection is active: the whole system Settings app,
     * the whole Play Store, and package installers. Detection is by package name only
     * (canRetrieveWindowContent stays false); this is best-effort, not OS-level enforcement.
     */
    val SENSITIVE_BLOCKED_PACKAGES = setOf(
        "com.android.settings",
        "com.android.vending",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        // UNVERIFIED guesses for POCO/MIUI. Confirm from logcat before shipping (see README-037-batch3.md).
        "com.miui.securitycenter",
        "com.lbe.security.miui",
        "com.android.permissioncontroller"
    )

    fun evaluate(plans: List<Plan>, settings: ProtectionSettings, now: Instant,
                 timerRemainingMillis: Long = 0, clockSuspect: Boolean = false,
                 pending: List<PendingChange> = emptyList()): ProtectionSnapshot {
        val today = now.atZone(PolicyClock.zone).toLocalDate()
        val states = linkedMapOf<String, PlanState>()
        val occurrences = mutableListOf<PlanOccurrence>()
        var boundary: Instant? = null
        fun consider(time: Instant) {
            if (time > now && time < (boundary ?: Instant.MAX)) boundary = time
        }
        if (timerRemainingMillis > 0) consider(now.plusMillis(timerRemainingMillis))
        // A pending change's due time is a boundary, so the existing alarm wakes us to apply it.
        for (c in pending) consider(Instant.ofEpochMilli(c.deadline.dueWall))
        fun at(day: LocalDate, time: LocalTime) = day.atTime(time).atZone(PolicyClock.zone).toInstant()

        var lockHours = false
        var lockGuard = false
        if (settings.masterEnabled) {
            val lead = Duration.ofMinutes(LOCK_HOURS_GUARD_MINUTES.toLong())
            for (offset in -1L..1L) {
                val day = today.plusDays(offset)
                val start = at(day, settings.lockHoursStart)
                val end = at(if (settings.lockHoursEnd < settings.lockHoursStart) day.plusDays(1) else day,
                    settings.lockHoursEnd)
                val guard = start.minus(lead)
                if (start <= now && now < end) lockHours = true
                else if (guard <= now && now < start) lockGuard = true
                consider(guard)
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
        return ProtectionSnapshot(
            now, settings, states, occurrences,
            plans.filter { states[it.id] == PlanState.ACTIVE }, timerRemainingMillis,
            lockHours, boundary, clockSuspect,
            strictEnabled = Loosening.strictEnabled(plans, settings),
            lockHoursGuardActive = lockGuard && !lockHours,
            pending = pending
        )
    }
}

/**
 * What counts as loosening, and how a delayed change is applied.
 * Rule of thumb: if it cannot be proven that the new configuration covers everything the old
 * strict configuration covered, it is loosening. Tightening and renames are always immediate.
 */
object Loosening {
    class SettingsSplit(val immediate: ProtectionSettings, val deferred: ProtectionSettings?)

    fun strictEnabled(plans: List<Plan>, settings: ProtectionSettings) =
        settings.masterEnabled && plans.any { it.enabled && it.strict }

    private fun minuteOfDay(t: LocalTime) = t.hour * 60 + t.minute

    private fun span(start: LocalTime, end: LocalTime): Int {
        val d = (minuteOfDay(end) - minuteOfDay(start) + 1440) % 1440
        return if (d == 0) 1440 else d
    }

    /**
     * True when [newStart, newEnd) is guaranteed to contain [oldStart, oldEnd) with the same day anchor.
     * A window that would only cover the old one via the previous day is treated as not covering.
     */
    fun windowCovers(newStart: LocalTime, newEnd: LocalTime, oldStart: LocalTime, oldEnd: LocalTime): Boolean {
        val shift = minuteOfDay(oldStart) - minuteOfDay(newStart)
        return shift >= 0 && shift + span(oldStart, oldEnd) <= span(newStart, newEnd)
    }

    /** [new] restricts at least as much as the enabled strict plan [old]. */
    fun planCovers(new: Plan?, old: Plan): Boolean {
        if (new == null || !new.enabled || !new.strict) return false
        if (new.guardMinutes < old.guardMinutes) return false
        if (!new.days.containsAll(old.days)) return false
        if (!windowCovers(new.startTime, new.endTime, old.startTime, old.endTime)) return false
        if (old.muteMessages && !new.muteMessages) return false
        return when {
            new.type == PlanType.PHONE_LOCK -> true
            old.type == PlanType.PHONE_LOCK -> false
            else -> new.packages.containsAll(old.packages)
        }
    }

    fun loosensPlan(old: Plan, new: Plan?) = old.enabled && old.strict && !planCovers(new, old)

    /** [new] == null means delete. */
    fun planChangeNeedsDelay(plans: List<Plan>, settings: ProtectionSettings, old: Plan, new: Plan?) =
        strictEnabled(plans, settings) && loosensPlan(old, new)

    /** Tightening fields go into [SettingsSplit.immediate]; if anything loosens, [SettingsSplit.deferred] is the full request. */
    fun splitSettings(plans: List<Plan>, current: ProtectionSettings, requested: ProtectionSettings): SettingsSplit {
        if (!strictEnabled(plans, current)) return SettingsSplit(requested, null)
        var immediate = requested
        var deferred = false
        if (current.masterEnabled && !requested.masterEnabled) {
            immediate = immediate.copy(masterEnabled = true); deferred = true
        }
        if (!windowCovers(requested.lockHoursStart, requested.lockHoursEnd,
                current.lockHoursStart, current.lockHoursEnd)) {
            immediate = immediate.copy(lockHoursStart = current.lockHoursStart, lockHoursEnd = current.lockHoursEnd)
            deferred = true
        }
        if (current.rejectCalls && !requested.rejectCalls) {
            immediate = immediate.copy(rejectCalls = true); deferred = true
        }
        if (current.muteMessages && !requested.muteMessages) {
            immediate = immediate.copy(muteMessages = true); deferred = true
        }
        return SettingsSplit(immediate, if (deferred) requested else null)
    }

    /** null = stale (plan gone or changed since the request) -> drop the request. */
    fun applyPlanOp(current: List<Plan>, base: Plan, target: Plan?): List<Plan>? {
        val existing = current.firstOrNull { it.id == base.id } ?: return null
        if (existing != base) return null
        return if (target == null) current.filterNot { it.id == base.id }
        else current.map { if (it.id == base.id) target else it }
    }

    /** Applies only the field groups that still equal [base]. null = nothing left to apply. */
    fun applySettingsOp(current: ProtectionSettings, base: ProtectionSettings, target: ProtectionSettings): ProtectionSettings? {
        var r = current
        if (target.masterEnabled != base.masterEnabled && current.masterEnabled == base.masterEnabled)
            r = r.copy(masterEnabled = target.masterEnabled)
        val baseHours = base.lockHoursStart to base.lockHoursEnd
        if ((target.lockHoursStart to target.lockHoursEnd) != baseHours &&
            (current.lockHoursStart to current.lockHoursEnd) == baseHours)
            r = r.copy(lockHoursStart = target.lockHoursStart, lockHoursEnd = target.lockHoursEnd)
        if (target.rejectCalls != base.rejectCalls && current.rejectCalls == base.rejectCalls)
            r = r.copy(rejectCalls = target.rejectCalls)
        if (target.muteMessages != base.muteMessages && current.muteMessages == base.muteMessages)
            r = r.copy(muteMessages = target.muteMessages)
        if (r.lockHoursStart == r.lockHoursEnd) return null
        return r.takeIf { it != current }
    }
}
