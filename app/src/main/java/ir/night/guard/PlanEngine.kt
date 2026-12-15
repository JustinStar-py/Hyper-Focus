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

/** Single source of truth for policy error and lock messages shared across engine, repository, and UI. */
object PolicyMessages {
    const val PENDING_PLAN_EXISTS = "برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن."
    const val TAMPER_LOCKED = "ساعت دستگاه مشکوک است؛ تغییرات فعلاً قفل‌اند."
    const val SAME_START_END = "شروع و پایان باید متفاوت باشند."
    const val SETTINGS_LOCKED = "تنظیمات الان قفل‌اند."
    const val PLAN_LOCKED = "این طرح الان قفل است."
    const val PLAN_DELETE_FORBIDDEN = "حذف این طرح مجاز نیست."
    const val PLAN_CHANGED = "طرح تغییر کرده است."
    const val PLAN_CHANGED_OR_DELETED = "طرح تغییر کرده یا حذف شده است."
    const val SETTINGS_CHANGED = "تنظیمات تغییر کرده‌اند."
    const val SENSITIVE_LOCKED_ACTION = "در زمان محافظت حساس، بازکردن تنظیمات سیستم و پنجرهٔ مجوزها بسته است."
}

enum class PlanType { PHONE_LOCK, APP_LOCK }
enum class PlanState { OFF, SCHEDULED, GUARD, ACTIVE }
/** GO_HOME = send HOME first, then lock (sensitive packages only). */
enum class FocusDisplay { NORMAL, OVERLAY, LOCK_SCREEN, GO_HOME }

/** Single source of truth describing why an action/switch/plan is locked. */
sealed class LockReason {
    data object TamperLocked : LockReason()
    data class TimerActive(val until: Instant) : LockReason()
    data class PlanActive(val planName: String?, val until: Instant?) : LockReason()
    data class PlanGuard(val planName: String?, val until: Instant?) : LockReason()
    data object LockHours : LockReason()
    data object LockHoursGuard : LockReason()
    data object PendingRequest : LockReason()

    fun describe(): String = when (this) {
        TamperLocked -> PolicyMessages.TAMPER_LOCKED
        is TimerActive -> "تایمر یک‌باره تا ساعت ${clock(until)} فعال است."
        is PlanActive -> when {
            until != null -> "طرح در حال اجراست و تا ساعت ${clock(until)} قفل است."
            else -> "طرح در حال اجراست و فعلاً قفل است."
        }
        is PlanGuard -> when {
            until != null -> "طرح در گارد است و تا پایان اجرا در ساعت ${clock(until)} قفل است."
            else -> "طرح در گارد است و فعلاً قفل است."
        }
        LockHours -> "اکنون در ساعت‌های قفل هستی؛ تغییر تا پایان این بازه قفل است."
        LockHoursGuard -> "در گارد پیش از ساعت‌های قفل هستی؛ تغییر فعلاً قفل است."
        PendingRequest -> PolicyMessages.PENDING_PLAN_EXISTS
    }
}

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
        require(startTime != endTime) { PolicyMessages.SAME_START_END }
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
    val muteMessages: Boolean = false,
    /** Optional DND-style repeated-call bypass: allows a caller ringing twice within 3 minutes. */
    val allowRepeatedCalls: Boolean = false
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

    /** Any period in which nothing may be loosened immediately. */
    val lockWindowActive get() = running || guardActive || lockHoursActive || lockHoursGuardActive

    /** Immediate loosening (outside any lock window and with trustworthy clock). */
    val canLoosenSettings get() = !lockWindowActive && !tamperLocked
    val canDisableMaster get() = canLoosenSettings

    /** Filing a loosening request (delayed 6h) is allowed whenever clock is not suspect. */
    val canFileLoosening get() = !tamperLocked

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

    /** Unified reason why the current lock window or tamper state blocks immediate loosening. */
    fun immediateWindowLockReason(): LockReason? = when {
        tamperLocked -> LockReason.TamperLocked
        timerActive -> LockReason.TimerActive(now.plusMillis(timerRemainingMillis))
        activePlans.isNotEmpty() -> {
            val active = activePlans.first()
            LockReason.PlanActive(active.name, occurrences.firstOrNull { it.plan.id == active.id }?.end)
        }
        guardActive -> {
            val guardId = planStates.entries.firstOrNull { it.value == PlanState.GUARD }?.key
            val occ = guardId?.let { id -> occurrences.firstOrNull { it.plan.id == id } }
            LockReason.PlanGuard(occ?.plan?.name, occ?.end)
        }
        lockHoursActive -> LockReason.LockHours
        lockHoursGuardActive -> LockReason.LockHoursGuard
        else -> null
    }

    /**
     * Unified lock reason for settings controls:
     * - Under strict protection: only [LockReason.TamperLocked] locks controls (tightening is immediate,
     *   loosening files a 6-hour delayed request).
     * - Without a strict plan: any active lock window locks settings.
     */
    fun settingsLockReason(): LockReason? = when {
        tamperLocked -> LockReason.TamperLocked
        strictEnabled -> null
        else -> immediateWindowLockReason()
    }

    /** Null-safe lock reason for editing/toggling a specific plan (never crashes on OFF plans). */
    fun planEditLockReason(planId: String, planName: String? = null): LockReason? {
        if (pendingFor(planId) != null) return LockReason.PendingRequest
        if (tamperLocked) return LockReason.TamperLocked
        if (timerActive) return LockReason.TimerActive(now.plusMillis(timerRemainingMillis))
        val occ = occurrences.firstOrNull { it.plan.id == planId }
        return when (planStates[planId]) {
            PlanState.ACTIVE -> LockReason.PlanActive(occ?.plan?.name ?: planName, occ?.end)
            PlanState.GUARD -> LockReason.PlanGuard(occ?.plan?.name ?: planName, occ?.end)
            else -> null
        }
    }

    fun pendingFor(planId: String): PendingChange.OfPlan? =
        pending.filterIsInstance<PendingChange.OfPlan>().firstOrNull { it.base.id == planId }

    fun pendingSettings(): List<PendingChange.OfSettings> =
        pending.filterIsInstance<PendingChange.OfSettings>()

    fun isSensitivePackage(pkg: String?, extraSensitive: Set<String> = emptySet()) =
        sensitiveProtectionActive && pkg != null &&
            (pkg in PlanEngine.SENSITIVE_BLOCKED_PACKAGES || pkg in extraSensitive)

    fun display(pkg: String?, exempt: Boolean, extraSensitive: Set<String> = emptySet()) = when {
        // Sensitive packages are never exempt while sensitive protection is on, even if
        // an exemption cache still lists them.
        isSensitivePackage(pkg, extraSensitive) -> FocusDisplay.GO_HOME
        exempt -> FocusDisplay.NORMAL
        strictPhoneLockActive -> FocusDisplay.LOCK_SCREEN
        phoneLockActive || (pkg != null && pkg in blockedPackages) -> FocusDisplay.OVERLAY
        else -> FocusDisplay.NORMAL
    }

    // Include consecutive future occurrences that extend this exact restriction.
    fun release(pkg: String? = null): Instant? {
        var until = now.plusMillis(timerRemainingMillis)
        for (o in occurrences) {
            if (o.start > until) break
            if (o.plan.type == PlanType.PHONE_LOCK || (pkg != null && pkg in o.plan.packages)) {
                until = maxOf(until, o.end)
            }
        }
        return until.takeIf { it > now && it < now.plus(Duration.ofDays(7)) }
    }
}

object PlanEngine {
    /**
     * Packages blocked whenever sensitive protection is active: system Settings, Play Store,
     * package installers, and the MIUI security apps. Augmented at runtime by dynamic intent
     * resolution in PolicyCoordinator.resolveDynamicSensitivePackages().
     *
     * The permission-controller packages are intentionally NOT blocked: the system
     * permission/role dialogs live there, and the app itself needs them (call-screening role
     * request, runtime permission dialogs). Blocking them made the call-rejection switch a
     * dead end — the role screen was sent home the moment it appeared (0.3.8 fix).
     */
    val SENSITIVE_BLOCKED_PACKAGES = setOf(
        "com.android.settings",
        "com.android.vending",
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.samsung.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.miui.securitycenter",
        "com.lbe.security.miui"
    )

    fun evaluate(
        plans: List<Plan>,
        settings: ProtectionSettings,
        now: Instant,
        timerRemainingMillis: Long = 0,
        clockSuspect: Boolean = false,
        pending: List<PendingChange> = emptyList()
    ): ProtectionSnapshot {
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
                val end = at(
                    if (settings.lockHoursEnd < settings.lockHoursStart) day.plusDays(1) else day,
                    settings.lockHoursEnd
                )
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
 * Exact coverage-based loosening rules using weekly interval unions.
 * Tightening, renames, and removing plans that are fully covered by remaining strict plans
 * are immediate; any genuine drop in strict coverage is delayed by LOOSENING_DELAY_HOURS.
 */
object Loosening {
    class SettingsSplit(val immediate: ProtectionSettings, val deferred: ProtectionSettings?)

    fun strictEnabled(plans: List<Plan>, settings: ProtectionSettings) =
        settings.masterEnabled && plans.any { it.enabled && it.strict }

    /**
     * Exact daily circular coverage check for lock hours (applies every day of the week).
     * True iff every minute active or guarded under [oldStart, oldEnd) is also active or guarded
     * under [newStart, newEnd), even across midnight boundaries.
     */
    fun windowCovers(newStart: LocalTime, newEnd: LocalTime, oldStart: LocalTime, oldEnd: LocalTime): Boolean {
        if (newStart == newEnd || oldStart == oldEnd) return false
        return WeeklyCoverage.dailyActive(newStart, newEnd)
            .containsAll(WeeklyCoverage.dailyActive(oldStart, oldEnd)) &&
            WeeklyCoverage.dailyProtected(newStart, newEnd, LOCK_HOURS_GUARD_MINUTES)
                .containsAll(WeeklyCoverage.dailyProtected(oldStart, oldEnd, LOCK_HOURS_GUARD_MINUTES))
    }

    /** Exact weekly interval comparison: [new] restricts at least as much as enabled strict plan [old]. */
    fun planCovers(new: Plan?, old: Plan): Boolean {
        if (new == null || !new.enabled || !new.strict) return false
        if (old.muteMessages && !new.muteMessages) return false
        val typeCovers = when {
            new.type == PlanType.PHONE_LOCK -> true
            old.type == PlanType.PHONE_LOCK -> false
            else -> new.packages.containsAll(old.packages)
        }
        if (!typeCovers) return false
        return WeeklyCoverage.planActive(new).containsAll(WeeklyCoverage.planActive(old)) &&
            WeeklyCoverage.planProtected(new).containsAll(WeeklyCoverage.planProtected(old))
    }

    /**
     * Union-level coverage across ALL enabled strict plans:
     * True iff every minute and dimension enforced by [oldPlans]'s strict plans is still
     * enforced by [newPlans]'s strict plans (phone lock, per-package app lock, guard windows,
     * strict call-rejection focus window, message muting, and always-on sensitive protection).
     */
    fun strictPlansCover(newPlans: List<Plan>, oldPlans: List<Plan>): Boolean {
        val oldStrict = oldPlans.filter { it.enabled && it.strict }
        if (oldStrict.isEmpty()) return true
        val newStrict = newPlans.filter { it.enabled && it.strict }
        if (newStrict.isEmpty()) return false

        // 1. Any strict plan active (governs strictFocusActive / call screening) & protected (guard+active)
        if (!WeeklyCoverage.unionActive(newStrict).containsAll(WeeklyCoverage.unionActive(oldStrict))) return false
        if (!WeeklyCoverage.unionProtected(newStrict).containsAll(WeeklyCoverage.unionProtected(oldStrict))) return false

        // 2. Strict phone lock coverage (active + protected)
        val oldPhone = oldStrict.filter { it.type == PlanType.PHONE_LOCK }
        val newPhone = newStrict.filter { it.type == PlanType.PHONE_LOCK }
        val newPhoneActive = WeeklyCoverage.unionActive(newPhone)
        val newPhoneProtected = WeeklyCoverage.unionProtected(newPhone)
        if (oldPhone.isNotEmpty()) {
            if (!newPhoneActive.containsAll(WeeklyCoverage.unionActive(oldPhone))) return false
            if (!newPhoneProtected.containsAll(WeeklyCoverage.unionProtected(oldPhone))) return false
        }

        // 3. Strict mute coverage
        val oldMute = oldStrict.filter { it.muteMessages }
        if (oldMute.isNotEmpty()) {
            val newMute = newStrict.filter { it.muteMessages }
            if (!WeeklyCoverage.unionActive(newMute).containsAll(WeeklyCoverage.unionActive(oldMute))) return false
        }

        // 4. Per-package strict app lock coverage (a strict PHONE_LOCK also covers every package)
        val oldPackages = LinkedHashSet<String>()
        for (p in oldStrict) {
            if (p.type == PlanType.APP_LOCK) oldPackages.addAll(p.packages)
        }
        for (pkg in oldPackages) {
            val oldCovering = oldStrict.filter { it.type == PlanType.PHONE_LOCK || pkg in it.packages }
            val newCovering = newStrict.filter { it.type == PlanType.PHONE_LOCK || pkg in it.packages }
            if (!WeeklyCoverage.unionActive(newCovering).containsAll(WeeklyCoverage.unionActive(oldCovering))) return false
            if (!WeeklyCoverage.unionProtected(newCovering).containsAll(WeeklyCoverage.unionProtected(oldCovering))) return false
        }
        return true
    }

    fun loosensPlan(old: Plan, new: Plan?) = old.enabled && old.strict && !planCovers(new, old)

    /**
     * [new] == null means delete. Uses multi-plan union coverage so deleting or narrowing a plan
     * that is already completely covered by other enabled strict plans is immediate rather than delayed.
     */
    fun planChangeNeedsDelay(plans: List<Plan>, settings: ProtectionSettings, old: Plan, new: Plan?): Boolean {
        if (!strictEnabled(plans, settings)) return false
        if (!old.enabled || !old.strict) return false
        val nextPlans = if (new == null) {
            plans.filterNot { it.id == old.id }
        } else {
            plans.map { if (it.id == old.id) new else it }
        }
        return !strictPlansCover(nextPlans, plans)
    }

    /** Tightening fields go into [SettingsSplit.immediate]; if anything loosens, [SettingsSplit.deferred] is the full request. */
    fun splitSettings(plans: List<Plan>, current: ProtectionSettings, requested: ProtectionSettings): SettingsSplit {
        if (!strictEnabled(plans, current)) return SettingsSplit(requested, null)
        var immediate = requested
        var deferred = false
        if (current.masterEnabled && !requested.masterEnabled) {
            immediate = immediate.copy(masterEnabled = true); deferred = true
        }
        if (!windowCovers(
                requested.lockHoursStart, requested.lockHoursEnd,
                current.lockHoursStart, current.lockHoursEnd
            )
        ) {
            immediate = immediate.copy(lockHoursStart = current.lockHoursStart, lockHoursEnd = current.lockHoursEnd)
            deferred = true
        }
        if (current.rejectCalls && !requested.rejectCalls) {
            immediate = immediate.copy(rejectCalls = true); deferred = true
        }
        if (current.muteMessages && !requested.muteMessages) {
            immediate = immediate.copy(muteMessages = true); deferred = true
        }
        if (!current.allowRepeatedCalls && requested.allowRepeatedCalls) {
            immediate = immediate.copy(allowRepeatedCalls = false); deferred = true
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
            (current.lockHoursStart to current.lockHoursEnd) == baseHours
        ) {
            r = r.copy(lockHoursStart = target.lockHoursStart, lockHoursEnd = target.lockHoursEnd)
        }
        if (target.rejectCalls != base.rejectCalls && current.rejectCalls == base.rejectCalls)
            r = r.copy(rejectCalls = target.rejectCalls)
        if (target.muteMessages != base.muteMessages && current.muteMessages == base.muteMessages)
            r = r.copy(muteMessages = target.muteMessages)
        if (target.allowRepeatedCalls != base.allowRepeatedCalls && current.allowRepeatedCalls == base.allowRepeatedCalls)
            r = r.copy(allowRepeatedCalls = target.allowRepeatedCalls)
        if (r.lockHoursStart == r.lockHoursEnd) return null
        return r.takeIf { it != current }
    }
}
