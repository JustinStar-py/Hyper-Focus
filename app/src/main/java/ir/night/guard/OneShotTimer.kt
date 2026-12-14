// Sonnet 5.5 — Hyper Focus 0.3.7 batch 1 (engine core), 2026-12-14 ~15:07 Tehran.
// Reconstructed from the LMArena page text; line breaks rebuilt from flattened
// code text (content verbatim). UNCOMPILED and UNTESTED.
// Batch 1 = OneShotTimer.kt + PlanEngine.kt + PlanRepository.kt, with the
// chunk-1 fixes and the user's 3 decisions applied:
//  - Minimum guard 30 min for strict plans (STRICT_MIN_GUARD_MINUTES), enforced
//    by Plan.requireSavable() on save; validate() untouched; old strict plans
//    are RAISED to 30 on load (withMinimumGuard), never rejected.
//  - 6-hour loosening delay (LOOSENING_DELAY_HOURS = 6, LOOSENING_DELAY_MS,
//    LOOSENING_DELAY as a single named constant; UI text must derive from
//    these). Only while strictEnabled. Loosening is defined conservatively in
//    the Loosening object (coverage comparison, not on/off): turning off,
//    deleting, un-stricting, narrowing type/packages/window/days/guard, or
//    turning off a plan's mute all count as loosening. Renames and tightening
//    are immediate. Pending requests are stored as OPERATIONS (not full
//    snapshots) with their base state, so a later tightening is never undone;
//    stale requests (plan/field changed since filing) are dropped on apply.
//    Settings split into immediate (tightening) + deferred (loosening) parts.
//    A request can only be FILED when editable (canEditPlan / canLoosenSettings
//    — not in guard, execution, lock hours or clock change). It APPLIES only
//    when due AND looseningWindowOpen (no running plan/guard/lock hours, clock
//    not suspect). Cancelling a pending request is immediate.
//  - Clock/reboot: same boot, elapsedRealtime decides and wall clock + suspect
//    are ignored (better than Sonnet's earlier text, since wall-clock tampering
//    cannot affect elapsed). After a reboot only the wall clock is left; a
//    suspect clock keeps the request waiting (fail-closed). Remaining hole:
//    moving the clock forward right after a reboot, before the first checkpoint,
//    is undetectable — closed by Settings being blocked under always-strict.
//    The deadline is added to nextBoundary, so the existing scheduler alarms at
//    the due moment without changes.
//  - Mute (hierarchical, Sonnet's design — this part was delegated to him):
//    muteMessagesActive = master && settings.muteMessages && (lock hours ||
//    timer || an active plan with muteMessages=true). The global switch is the
//    capability; if off, nothing is muted — so the ON default for old plans
//    does not change user behavior. In lock hours only the global switch is
//    effective. Turning off mute on a strict plan is loosening (delayed).
//  - Other engine changes: lockHoursGuardActive (30 min guard before lock
//    hours) + tamperLocked (clockSuspect && masterEnabled), both activate
//    sensitive protection. canDisableMaster is now false also in lock hours,
//    in the guard before them, and on clock change (UI must show the reason).
//    monitor now includes sensitiveProtectionActive (before, in lock hours
//    without a plan the service might not have watched). FocusDisplay.GO_HOME
//    is NOT in this batch (would break the service's when) — comes with the
//    service batch.
//  - Repository: constructor never throws; a broken plan is skipped (counted)
//    and the rest stay; a fully broken plans_json is restored from
//    plans_json_backup; writes are a single atomic commit; loadProblem MUST be
//    wired to the heartbeat notification (empty list + loadProblem = fail-open).
//    Migration no longer creates a «خواب شبانه» plan from theme_mode /
//    last_wall / test_lock_end_sec alone.
//  - OneShotTimer.remaining: a corrupted negative duration can no longer make
//    coerceIn throw; the suspect branch is now fail-closed even when
//    savedRemaining < 0 (previously it trusted the wall clock then).
//  - Sonnet's self-correction: in 0.3.6, phoneLockActive does NOT become true
//    for lock hours — lock hours only activate Settings protection, they do NOT
//    bring the focus screen. Two texts in UI batches 3–4 said otherwise (the
//    lock-hours reason in focus(), the «صفحهٔ تمرکز نمایش داده می‌شود» subtitle
//    in Settings) — he will fix them in the final UI batch.
//  - Sonnet has NOT seen PolicyCoordinator or GuardRuntime; he kept the
//    signatures he saw (evaluate, save(List<Plan>), save(ProtectionSettings),
//    canEditPlan, display). All new fields have defaults.
// FEREYDOUN'S VERIFICATION (against 0.3.6 code, 2026-12-14):
//  - String.fa() exists (TimeText.kt); GuardStore.THEME_DARK/THEME_LIGHT exist.
//  - GuardStore still constructs PlanRepository(prefs) with the same signature.
//  - Plan(...) with 10 positional args still works — muteMessages is the 11th
//    param with a default (verify the grep below for construction sites).
//  - evaluate() gains a `pending` param with a default — existing callers
//    compile. canDisableMaster / canEditPlan / display / strictFocusActive /
//    monitor all still exist on the snapshot (monitor's meaning changed).
//  - MISSING by design, for batch 2: GuardStore.delayClock() (referenced in
//    the DelayClock doc — does not exist yet), the coordinator wiring
//    (savePlan/deletePlan/updateSettings/reconcile + applyDue), MessageQuietMode
//    switching from strictFocusActive to muteMessagesActive, FocusDisplay.GO_HOME
//    + the GO_HOME-first relock fix, and the POCO packages
//    (com.miui.securitycenter, com.lbe.security.miui,
//    com.android.permissioncontroller) are STILL NOT in SENSITIVE_BLOCKED_PACKAGES.
//  - Batch-2 contract (from Sonnet's reply): GuardStore.delayClock() =
//    DelayClock(wall, elapsedRealtime, bootCount, clockSuspect(persist=false));
//    savePlan/deletePlan: if planChangeNeedsDelay && canEditPlan →
//    requestPlanChange, else save; reject editing a plan with a pending request;
//    updateSettings: splitSettings, save immediate, requestSettingsChange for
//    deferred if canLoosenSettings else a lock error; reconcile: after
//    evaluate(..., pending = repository.pending) call applyDue(clock,
//    snapshot.looseningWindowOpen) and re-evaluate if anything applied.
//  - BLOCKER: LMArena daily limit reached after this reply — resets 23:35
//    tonight (2026-12-14). Batch 2 («ادامه») cannot be sent until then.
//  - Three confirmations Sonnet asked before batch 2: (1) global mute switch
//    as capability + per-plan switch under it — CONFIRMED by Fereydoun under
//    the user's delegation (user already decided per-plan + global switches);
//    (2) requests filable ONLY outside guard/execution/lock hours, or also
//    mid-plan to apply in the morning? — PENDING WITH THE USER (strictest =
//    outside only); (3) same-boot elapsed decisive, suspicion only delays after
//    reboot — CONFIRMED by Fereydoun (technical detail, Sonnet's reasoning is
//    sound: safer against clock tampering).
package ir.night.guard

/** Millisecond values. A boot change invalidates the old elapsed-realtime deadline. */
internal data class OneShotTimer(
    val wallEnd: Long,
    val elapsedEnd: Long,
    val checkpoint: Long,
    val boot: Int,
    val savedRemaining: Long,
    val duration: Long
) {
    fun sameBoot(bootCount: Int, elapsed: Long) = boot == bootCount && elapsed >= checkpoint

    // See DelayDeadline: forward date + reboot is an accepted risk.
    fun remaining(wall: Long, elapsed: Long, bootCount: Int, suspect: Boolean): Long {
        // A corrupted negative duration must not make coerceIn throw (min > max).
        val total = duration.coerceAtLeast(0)
        val limit = if (savedRemaining < 0) total else savedRemaining.coerceIn(0, total)
        return when {
            sameBoot(bootCount, elapsed) -> elapsedEnd - elapsed
            // Different boot and the wall clock cannot be trusted: fail closed.
            // (Previously this branch required savedRemaining >= 0 and otherwise trusted the wall clock.)
            suspect -> limit - elapsed
            else -> wallEnd - wall
        }.coerceIn(0, limit)
    }
}

/** One reading of every clock the delay logic needs. Built by GuardStore.delayClock(). */
data class DelayClock(
    val wallMs: Long,
    val elapsedMs: Long,
    val boot: Int,
    val suspect: Boolean
)

/**
 * ACCEPTED RISK (product decision): time the phone is powered off counts toward the delay.
 * After a reboot only the wall clock is left. If the date is moved forward and the device is
 * rebooted before the first clockSuspect() check runs, isDue() can become true early.
 * In practice this needs adb, because Settings is blocked while sensitive protection is on.
 * OneShotTimer has the same exposure (the `else -> wallEnd - wall` branch of remaining()).
 */
/**
 * Deadline of a delayed (loosening) change. Same boot: monotonic elapsed time decides and the wall
 * clock is ignored, so changing the date cannot shorten the wait. After a reboot only the wall clock
 * is left, so a suspect clock keeps the request waiting.
 */
data class DelayDeadline(
    val dueWall: Long,
    val dueElapsed: Long,
    val createdElapsed: Long,
    val boot: Int,
    val delayMs: Long
) {
    fun sameBoot(c: DelayClock) = boot == c.boot && c.elapsedMs >= createdElapsed

    fun isDue(c: DelayClock): Boolean = when {
        sameBoot(c) -> c.elapsedMs >= dueElapsed
        c.suspect -> false
        else -> c.wallMs >= dueWall
    }

    /** For display only. */
    fun remainingMs(c: DelayClock): Long {
        val left = if (sameBoot(c)) dueElapsed - c.elapsedMs else dueWall - c.wallMs
        return left.coerceIn(0, delayMs.coerceAtLeast(0))
    }

    companion object {
        fun start(c: DelayClock, delayMs: Long) =
            DelayDeadline(c.wallMs + delayMs, c.elapsedMs + delayMs, c.elapsedMs, c.boot, delayMs)
    }
}
