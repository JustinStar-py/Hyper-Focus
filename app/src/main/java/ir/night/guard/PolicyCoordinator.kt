// Sonnet 5.5 — Hyper Focus 0.3.7 batch 2 (coordinator + store + quiet mode), 2026-12-14 ~16:01 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See README-037-batch1.md in this directory for the batch-1 notes.
// Batch 2 = PolicyCoordinator.kt + GuardStore.kt (only delayClock + overload added)
// + MessageQuietMode.kt.
// DELIBERATE DEVIATION (Sonnet, and he is right): the contract I sent him said
// «if needsDelay && canEditPlan → request, else save» and «updateSettings needs
// canLoosenSettings». With confirmation 2 (mid-plan filing allowed), that
// contract was a SECURITY BUG: a loosening change to an ACTIVE or GUARD plan
// (canEditPlan false) would have fallen into the «else save» branch and been
// saved directly. Sonnet prioritised confirmation 2: filing is blocked ONLY by
// tamperLocked (canFileLoosening = !tamperLocked); immediate save still
// requires canEditPlan for non-loosening changes. If the user ever wants filing
// restricted to outside lock windows again, only canFileLoosening's body
// changes. He also suggests moving this to ProtectionSnapshot and fixing the
// canLoosenSettings comment («requests may be filed only here») and NOT
// disabling switches via canDisableMaster in the UI.
// Other batch-2 changes:
//  - New API: savePlan/deletePlan/updateSettings return ChangeOutcome
//    (APPLIED / REQUESTED / PARTIAL) so the UI can show «request filed, applies
//    after 6h and the end of the lock». Callers that ignore the value still
//    compile. cancelPending(id) and a pending property added.
//  - No-strict path in updateSettings keeps the OLD canLoosenSettings lock
//    (otherwise lock-hours could be changed mid lock-hours with no strict plan).
//    With a strict plan, the immediate (tightening) part is always allowed.
//  - Snapshot cache now also keys on pending identity (===); commit always
//    builds a new list, so identity comparison is enough. Without this,
//    nextBoundary would go stale because a request's deadline counts as a
//    boundary. plans/settings/pending are read once into locals.
//  - Extra wake boundary for requests: evaluate() only builds a boundary from
//    dueWall, but in the same boot elapsed decides. If the alarm fires a few
//    seconds early, applyDue would say «not yet» and no alarm would remain
//    until some unrelated boundary. snapshot() now adds a boundary from
//    remainingMs + WAKE_MARGIN_MS (1s). No boundary when the clock is suspect
//    after a reboot (avoids pointless repeating alarms).
//  - Unified clock: delayClock() per the contract, plus the
//    delayClock(wall, suspect) overload; the coordinator uses the overload so
//    injected wallMillis (tests) and the snapshot's suspect verdict stay
//    consistent.
//  - reconcile: applyDue errors are recorded (recordError) and the request
//    stays for the next reconcile; re-evaluates when anything was applied OR a
//    stale request was dropped (the contract only said «applied»; dropping a
//    stale request also changes the pending list).
//  - .fa() is already consistent: messages with interpolated numbers have it,
//    the rest use Persian literal digits. Sonnet's new messages have no
//    interpolated numbers.
//  - MessageQuietMode.reconcile now takes muteActive (snapshot.muteMessagesActive)
//    instead of strictFocus; the decision lives in exactly one place. Single
//    call site (PolicyCoordinator.reconcile).
//  - GuardStore: ONLY delayClock() + overload added (verify with diff).
// NOT DONE (Sonnet asks for the files): the heartbeat notification is NOT
// wired. He built PolicyCoordinator.failOpenProblem (non-null when plans are
// unreadable and none loaded) and logs it in reconcile, but he does not have
// GuardHeartbeat.kt or its sync signature, so he did not guess a call. NEXT:
// send GuardHeartbeat.kt (+ FocusForegroundService.kt if needed) and ask him
// to wire it.
// RESIDUAL RISK (Sonnet, untested): clockSuspect after a reboot only catches
// clock ROLLBACK. If someone moves the date FORWARD and reboots before any
// check, isDue after the reboot may become true early via wallMs. Settings is
// blocked under sensitive protection, so this needs an external tool like adb.
// Possible fix: persist the request's remaining time in a checkpoint like
// OneShotTimer does — out of scope for this batch. (User's «close all ways»
// instruction: this hole is worth closing in a later batch — ask the user.)
// FEREYDOUN'S VERIFICATION (against 0.3.6 code + batch 1, 2026-12-14):
//  - All batch-1 APIs used exist: Loosening.planChangeNeedsDelay /
//    splitSettings / strictEnabled, PendingChange, DelayClock,
//    snapshot.canEditPlan / tamperLocked / canLoosenSettings /
//    looseningWindowOpen / muteMessagesActive / clockSuspect / nextBoundary /
//    timerActive / settings / pending, repository.pending / loadProblem /
//    applyDue / cancelPending / requestPlanChange / requestSettingsChange.
//  - Callers of savePlan/deletePlan/updateSettings ignore the return value
//    (verify with the grep below) — still compile. MessageQuietMode.reconcile
//    has exactly one call site (PolicyCoordinator.reconcile).
//  - GuardHeartbeat.sync(appContext, snapshot) and
//    FocusForegroundService.sync(appContext, snapshot) calls unchanged.
//  - savePlan: requireSavable() runs before the canEditPlan check — a strict
//    plan with guard < 30 can never be saved. hasPendingPlan check blocks a
//    second request for the same plan.
package ir.night.guard

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import java.time.Instant

private const val TAG = "GuardPolicy"

/** Extra delay after a computed due time so the alarm never fires a hair before the monotonic deadline. */
private const val WAKE_MARGIN_MS = 1_000L

private const val MSG_PENDING_EXISTS = "برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن."
private const val MSG_TAMPER_LOCKED = "ساعت دستگاه مشکوک است؛ تغییرات فعلاً قفل‌اند."

/** What happened to a requested change: applied now, queued behind the loosening delay, or both. */
enum class ChangeOutcome { APPLIED, REQUESTED, PARTIAL }

data class AppEntry(
    val packageName: String,
    val label: String,
    val system: Boolean
)

class PolicyCoordinator(context: Context, private val wallMillis: () -> Long = System::currentTimeMillis) {
    private val appContext = context.applicationContext
    val store = GuardStore(appContext)

    private val repository = store.repository
    val plans get() = repository.plans
    val pending get() = repository.pending

    /**
     * Non-null when plans could not be read and none are loaded: protection is effectively OFF (fail-open).
     * The heartbeat notification must show this.
     */
    val failOpenProblem: String? get() = repository.plansProblem?.takeIf { repository.plans.isEmpty() }

    // Reuse the weekly occurrence list between boundaries on the accessibility hot path.
    // The cache is keyed on the identity of the plans/pending lists (the repository always replaces
    // them on commit) and on settings equality.
    private var cached: ProtectionSnapshot? = null
    private var cachedPlans: List<Plan>? = null
    private var cachedPending: List<PendingChange>? = null
    private var cachedOffset = 0L
    private var reportedLoadProblem: String? = null

    @Synchronized
    fun snapshot(persistClock: Boolean = false): ProtectionSnapshot {
        val wall = wallMillis()
        val suspect = store.clockSuspect(wall, persistClock)
        val offset = store.scheduleOffset()
        val now = Instant.ofEpochMilli(wall + offset)
        val remaining = store.resolveTimerRemaining(wall, persistClock)
        // Read once: the three lists are committed one after another.
        val plans = repository.plans
        val settings = repository.settings
        val pending = repository.pending
        val previous = cached
        val state = if (previous != null && cachedPlans === plans && cachedPending === pending &&
            previous.settings == settings && cachedOffset == offset &&
            now >= previous.now && now < (previous.nextBoundary ?: Instant.MAX) &&
            !previous.timerActive && remaining == 0L) {
            previous.copy(now = now, clockSuspect = suspect)
        } else {
            PlanEngine.evaluate(plans, settings, now, remaining, suspect, pending).also {
                cached = it
                cachedPlans = plans
                cachedPending = pending
                cachedOffset = offset
            }
        }
        // AlarmManager uses wall time even while a running plan follows the elapsed clock.
        val shifted = if (offset == 0L) state else state.copy(nextBoundary = state.nextBoundary?.minusMillis(offset))
        // evaluate() only knows dueWall. In the same boot the monotonic deadline decides, so also wake at
        // that moment; otherwise an alarm that fires slightly early would leave the request waiting
        // until some unrelated boundary.
        val wake = pendingWake(pending, store.delayClock(wall, suspect))
        val boundary = shifted.nextBoundary
        val result = if (wake != null && (boundary == null || wake < boundary)) shifted.copy(nextBoundary = wake) else shifted
        return result.copy(failOpenProblem = repository.plansProblem?.takeIf { plans.isEmpty() })
    }

    private fun pendingWake(pending: List<PendingChange>, clock: DelayClock): Instant? {
        var wake = Long.MAX_VALUE
        for (c in pending) {
            val d = c.deadline
            if (d.isDue(clock)) continue                         // due now: applyDue decides, no alarm needed
            if (!d.sameBoot(clock) && clock.suspect) continue    // waiting on a trustworthy clock: nothing to wait for
            val left = d.remainingMs(clock)
            if (left > 0) wake = minOf(wake, clock.wallMs + left + WAKE_MARGIN_MS)
        }
        return if (wake == Long.MAX_VALUE) null else Instant.ofEpochMilli(wake)
    }

    private fun clockFor(s: ProtectionSnapshot) = store.delayClock(wallMillis(), s.clockSuspect)

    /**
     * Filing a loosening request is allowed in every lock window (user decision): it only takes effect
     * once its deadline passed AND looseningWindowOpen holds. Only a suspect clock blocks filing.
     */
    private fun canFileLoosening(s: ProtectionSnapshot) = !s.tamperLocked

    private fun hasPendingPlan(id: String) =
        repository.pending.any { it is PendingChange.OfPlan && it.base.id == id }

    @Synchronized
    fun savePlan(plan: Plan, original: Plan? = null): ChangeOutcome {
        plan.requireSavable()
        val current = plans.find { it.id == plan.id }
        check(current == original) { "طرح تغییر کرده است." }
        check(!hasPendingPlan(plan.id)) { MSG_PENDING_EXISTS }
        val s = snapshot(true)
        if (current != null && Loosening.planChangeNeedsDelay(plans, repository.settings, current, plan)) {
            check(canFileLoosening(s)) { MSG_TAMPER_LOCKED }
            repository.requestPlanChange(current, plan, clockFor(s))
            reconcile("plan-request", true)
            return ChangeOutcome.REQUESTED
        }
        check(s.canEditPlan(plan.id)) { "این طرح الان قفل است." }
        repository.save(if (current == null) plans + plan else plans.map { if (it == current) plan else it })
        reconcile("plan", true)
        return ChangeOutcome.APPLIED
    }

    @Synchronized
    fun deletePlan(plan: Plan): ChangeOutcome {
        check(plan in plans) { "طرح تغییر کرده یا حذف شده است." }
        check(!hasPendingPlan(plan.id)) { MSG_PENDING_EXISTS }
        val s = snapshot(true)
        if (Loosening.planChangeNeedsDelay(plans, repository.settings, plan, null)) {
            check(canFileLoosening(s)) { MSG_TAMPER_LOCKED }
            repository.requestPlanChange(plan, null, clockFor(s))
            reconcile("delete-request", true)
            return ChangeOutcome.REQUESTED
        }
        check(s.canEditPlan(plan.id)) { "حذف این طرح مجاز نیست." }
        repository.save(plans - plan)
        reconcile("delete", true)
        return ChangeOutcome.APPLIED
    }

    @Synchronized
    fun updateSettings(next: ProtectionSettings, previous: ProtectionSettings): ChangeOutcome {
        require(next.lockHoursStart != next.lockHoursEnd) { "شروع و پایان باید متفاوت باشند." }
        val s = snapshot(true)
        check(s.settings == previous) { "تنظیمات تغییر کرده‌اند." }
        check(!s.tamperLocked) { MSG_TAMPER_LOCKED }
        if (next == previous) return ChangeOutcome.APPLIED

        val split = Loosening.splitSettings(plans, previous, next)
        val deferred = split.deferred
        if (deferred == null) {
            // No delay applies. Without an enabled strict plan the old rule stays: nothing changes
            // inside a lock window. With one, this is a pure tightening and is always allowed.
            if (!Loosening.strictEnabled(plans, previous)) {
                check(s.canLoosenSettings) { "تنظیمات الان قفل‌اند." }
            }
            repository.save(split.immediate)
            reconcile("settings", true)
            return ChangeOutcome.APPLIED
        }

        val tightened = split.immediate != previous
        try {
            if (tightened) repository.save(split.immediate)
            // Base = what is current after the immediate part, so the request differs only in loosening fields.
            repository.requestSettingsChange(repository.settings, deferred, clockFor(s))
        } finally {
            reconcile("settings-request", true)
        }
        return if (tightened) ChangeOutcome.PARTIAL else ChangeOutcome.REQUESTED
    }

    /** Cancelling only tightens: allowed always, immediate. */
    @Synchronized
    fun cancelPending(id: String): Boolean {
        val removed = repository.cancelPending(id)
        if (removed) reconcile("cancel-request", true)
        return removed
    }

    @Synchronized
    fun startTimer(minutes: Int) {
        require(minutes in 1..120) { "مدت تایمر باید بین ۱ و ۱۲۰ دقیقه باشد." }
        check(!snapshot(true).timerActive) { "تایمر یک‌باره فعال است." }
        store.startTimer(wallMillis() / 1000, minutes * 60L)
        reconcile("timer", true)
    }

    @Synchronized
    fun reconcile(reason: String, forceApply: Boolean = false): ProtectionSnapshot {
        GuardRuntime.logLastProcessExit(appContext)
        store.cleanupAfterUnlock(appContext)
        var snapshot = snapshot(true)

        if (repository.pending.isNotEmpty()) {
            val result = runCatching { repository.applyDue(clockFor(snapshot), snapshot.looseningWindowOpen) }
                .onFailure { store.recordError("applyDue", it) }
                .getOrNull()
            if (result != null && (result.applied.isNotEmpty() || result.dropped.isNotEmpty())) {
                Log.i(TAG, "Pending changes during $reason: applied=${result.applied.size} dropped=${result.dropped.size}")
                // Plans/settings/pending changed: evaluate again so everything below sees the final state.
                snapshot = snapshot(true)
            }
        }

        val problem = repository.loadProblem
        if (problem != reportedLoadProblem) {
            reportedLoadProblem = problem
            if (problem != null) {
                if (failOpenProblem != null) Log.e(TAG, "Plans unreadable, protection is OFF: $problem")
                else Log.w(TAG, "Load problem: $problem")
            }
        }

        runCatching { PolicyScheduler.scheduleNext(appContext, snapshot, forceApply) }.onFailure {
            store.recordError("schedule", it)
            PolicyScheduler.scheduleFallback(appContext)
        }
        runCatching { GuardHeartbeat.sync(appContext, snapshot) }
            .onFailure { Log.w(TAG, "Heartbeat sync failed during $reason", it) }
        runCatching { FocusForegroundService.sync(appContext, snapshot) }
            .onFailure { Log.w(TAG, "Foreground/status notification sync failed during $reason", it) }
        runCatching { MessageQuietMode.reconcile(appContext, store, snapshot.muteMessagesActive) }
            .onFailure { Log.w(TAG, "Notification policy unavailable during $reason", it) }
        GuardRuntime.mainHandler.post { GuardRuntime.focusService?.refresh() }
        return snapshot
    }

    fun safeCommunicationPackages(): Set<String> {
        val pm = appContext.packageManager
        val packages = LinkedHashSet<String>()

        val telecom = appContext.getSystemService(TelecomManager::class.java)
        telecom?.defaultDialerPackage?.let(packages::add)
        telecom?.systemDialerPackage?.let(packages::add)
        runCatching { Telephony.Sms.getDefaultSmsPackage(appContext) }.getOrNull()?.let(packages::add)

        val intents = listOf(
            Intent(Intent.ACTION_DIAL, Uri.parse("tel:123")),
            Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:123")),
            Intent(AlarmClock.ACTION_SET_ALARM),
            Intent("com.android.phone.EmergencyDialer.DIAL"),
            Intent("android.telephony.action.EMERGENCY_DIAL")
        )
        for (intent in intents) {
            resolveDefaultActivity(pm, intent)?.activityInfo?.packageName?.let(packages::add)
        }
        // Settings stays in this set so the app-picker never offers it as a blockable
        // app. It is NOT unconditionally exempt: FocusAccessibilityService only treats
        // it as exempt while sensitive protection is off (brief §10 blocks Settings
        // during a strict plan, a running timer, or global lock hours).
        packages.add("com.android.settings")
        packages.add("android")
        packages.add("com.android.systemui")
        packages.add(appContext.packageName)
        resolveDefaultActivity(pm, Intent(android.provider.Settings.ACTION_SETTINGS))
            ?.activityInfo?.packageName?.let(packages::add)
        return packages
    }

    fun listUserLaunchableApps(): List<AppEntry> {
        val pm = appContext.packageManager
        val essential = safeCommunicationPackages()
        return queryUserLauncherApps(pm)
            .filterNot { it.packageName in essential }
            .map { appInfo ->
                AppEntry(
                    packageName = appInfo.packageName,
                    label = pm.getApplicationLabel(appInfo).toString(),
                    system = appInfo.flags and ApplicationInfo.FLAG_SYSTEM != 0
                )
            }
            .sortedBy { it.label.lowercase() }
    }

    // H2: include launchable system apps (e.g., Chrome, YouTube) while excluding self and safeCommunicationPackages.
    private fun queryUserLauncherApps(pm: PackageManager): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
        return activities
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != appContext.packageName }
            .distinctBy { it.packageName }
    }

    private fun resolveDefaultActivity(pm: PackageManager, intent: Intent): ResolveInfo? {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.resolveActivity(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }
    }
}
