package ir.night.guard

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.provider.AlarmClock
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "GuardPolicy"

/** Extra delay after a computed due time so the alarm never fires a hair before the monotonic deadline. */
private const val WAKE_MARGIN_MS = 1_000L

/** What happened to a requested change: applied now, queued behind the loosening delay, or both. */
enum class ChangeOutcome { APPLIED, REQUESTED, PARTIAL }

data class AppEntry(
    val packageName: String,
    val label: String,
    val system: Boolean,
    val normalizedLabel: String = PersianSearch.normalize(label),
    val normalizedPackage: String = PersianSearch.normalize(packageName)
)

class PolicyCoordinator(
    context: Context,
    private val wallMillis: () -> Long = System::currentTimeMillis
) {
    private val appContext = context.applicationContext
    val store = GuardStore(appContext)

    private val repository = store.repository
    val plans get() = repository.plans
    val pending get() = repository.pending

    /**
     * Non-null when plans could not be read and none are loaded: protection is effectively OFF (fail-open).
     * The heartbeat notification must show this.
     */
    val failOpenProblem: String?
        get() = repository.currentState().let { st -> st.plansProblem?.takeIf { st.plans.isEmpty() } }

    /** Dedicated lock serializing all mutations & reconciliations — NEVER acquired by lock-free snapshot(false). */
    private val writeLock = Any()

    private class SnapshotCache(
        val snapshot: ProtectionSnapshot,
        val repoState: RepoState,
        val offset: Long
    )

    private val cacheRef = AtomicReference<SnapshotCache?>(null)
    @Volatile
    private var reportedLoadProblem: String? = null

    /**
     * Lock-free on the hot path ([persistClock] == false): reads atomic [RepoState], lock-free
     * [ClockVerdict], and [SnapshotCache] with zero mutex contention against [reconcile] and zero
     * main-thread disk I/O.
     */
    fun snapshot(persistClock: Boolean = false): ProtectionSnapshot {
        val wall = wallMillis()
        val clockVerdict = store.evaluateClock(wall, persistClock)
        val suspect = clockVerdict.suspect
        val offset = clockVerdict.offset
        val now = Instant.ofEpochMilli(wall + offset)
        val remaining = store.resolveTimerRemaining(wall, persistClock)
        val repoState = repository.currentState()

        val prev = cacheRef.get()
        val state = if (
            prev != null &&
            prev.repoState === repoState &&
            prev.offset == offset &&
            now >= prev.snapshot.now &&
            now < (prev.snapshot.nextBoundary ?: Instant.MAX) &&
            !prev.snapshot.timerActive &&
            remaining == 0L
        ) {
            prev.snapshot.copy(now = now, clockSuspect = suspect)
        } else {
            PlanEngine.evaluate(
                repoState.plans,
                repoState.settings,
                now,
                remaining,
                suspect,
                repoState.pending
            ).also { evaluated ->
                cacheRef.set(SnapshotCache(evaluated, repoState, offset))
            }
        }
        // AlarmManager uses wall time even while a running plan follows the elapsed clock.
        val shifted = if (offset == 0L) state else state.copy(nextBoundary = state.nextBoundary?.minusMillis(offset))
        // evaluate() only knows dueWall. In the same boot the monotonic deadline decides, so also wake at
        // that moment; otherwise an alarm that fires slightly early would leave the request waiting
        // until some unrelated boundary.
        val wake = pendingWake(repoState.pending, store.delayClock(wall, suspect))
        val boundary = shifted.nextBoundary
        val result = if (wake != null && (boundary == null || wake < boundary)) {
            shifted.copy(nextBoundary = wake)
        } else {
            shifted
        }
        return result.copy(failOpenProblem = repoState.plansProblem?.takeIf { repoState.plans.isEmpty() })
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
    private fun canFileLoosening(s: ProtectionSnapshot) = s.canFileLoosening

    private fun hasPendingPlan(id: String) =
        repository.pending.any { it is PendingChange.OfPlan && it.base.id == id }

    fun savePlan(plan: Plan, original: Plan? = null): ChangeOutcome = synchronized(writeLock) {
        plan.requireSavable()
        val current = plans.find { it.id == plan.id }
        check(current == original) { PolicyMessages.PLAN_CHANGED }
        check(!hasPendingPlan(plan.id)) { PolicyMessages.PENDING_PLAN_EXISTS }
        val s = snapshot(true)
        if (current != null && Loosening.planChangeNeedsDelay(plans, repository.settings, current, plan)) {
            check(canFileLoosening(s)) { PolicyMessages.TAMPER_LOCKED }
            repository.requestPlanChange(current, plan, clockFor(s))
            reconcile("plan-request", true)
            return@synchronized ChangeOutcome.REQUESTED
        }
        check(s.canEditPlan(plan.id)) { PolicyMessages.PLAN_LOCKED }
        repository.save(if (current == null) plans + plan else plans.map { if (it == current) plan else it })
        reconcile("plan", true)
        ChangeOutcome.APPLIED
    }

    fun deletePlan(plan: Plan): ChangeOutcome = synchronized(writeLock) {
        check(plan in plans) { PolicyMessages.PLAN_CHANGED_OR_DELETED }
        check(!hasPendingPlan(plan.id)) { PolicyMessages.PENDING_PLAN_EXISTS }
        val s = snapshot(true)
        if (Loosening.planChangeNeedsDelay(plans, repository.settings, plan, null)) {
            check(canFileLoosening(s)) { PolicyMessages.TAMPER_LOCKED }
            repository.requestPlanChange(plan, null, clockFor(s))
            reconcile("delete-request", true)
            return@synchronized ChangeOutcome.REQUESTED
        }
        check(s.canEditPlan(plan.id)) { PolicyMessages.PLAN_DELETE_FORBIDDEN }
        repository.save(plans - plan)
        reconcile("delete", true)
        ChangeOutcome.APPLIED
    }

    fun updateSettings(next: ProtectionSettings, previous: ProtectionSettings): ChangeOutcome = synchronized(writeLock) {
        require(next.lockHoursStart != next.lockHoursEnd) { PolicyMessages.SAME_START_END }
        val s = snapshot(true)
        check(s.settings == previous) { PolicyMessages.SETTINGS_CHANGED }
        check(!s.tamperLocked) { PolicyMessages.TAMPER_LOCKED }
        if (next == previous) return@synchronized ChangeOutcome.APPLIED

        val split = Loosening.splitSettings(plans, previous, next)
        val deferred = split.deferred
        if (deferred == null) {
            if (!Loosening.strictEnabled(plans, previous)) {
                check(s.canLoosenSettings) { PolicyMessages.SETTINGS_LOCKED }
            }
            repository.save(split.immediate)
            reconcile("settings", true)
            return@synchronized ChangeOutcome.APPLIED
        }

        val tightened = split.immediate != previous
        try {
            if (tightened) repository.save(split.immediate)
            // Base = what is current after the immediate part, so the request differs only in loosening fields.
            repository.requestSettingsChange(repository.settings, deferred, clockFor(s))
        } finally {
            reconcile("settings-request", true)
        }
        if (tightened) ChangeOutcome.PARTIAL else ChangeOutcome.REQUESTED
    }

    /** Cancelling only tightens: allowed always, immediate. */
    fun cancelPending(id: String): Boolean = synchronized(writeLock) {
        val removed = repository.cancelPending(id)
        if (removed) reconcile("cancel-request", true)
        removed
    }

    fun startTimer(minutes: Int) = synchronized(writeLock) {
        require(minutes in 1..120) { "مدت تایمر باید بین ۱ و ۱۲۰ دقیقه باشد." }
        check(!snapshot(true).timerActive) { "تایمر یک‌باره فعال است." }
        store.startTimer(wallMillis() / 1000, minutes * 60L)
        reconcile("timer", true)
    }

    fun reconcile(reason: String, forceApply: Boolean = false): ProtectionSnapshot = synchronized(writeLock) {
        GuardRuntime.logLastProcessExit(appContext)
        store.cleanupAfterUnlock(appContext)
        var snapshot = snapshot(true)

        if (repository.pending.isNotEmpty()) {
            val result = runCatching { repository.applyDue(clockFor(snapshot), snapshot.looseningWindowOpen) }
                .onFailure { store.recordError("applyDue", it) }
                .getOrNull()
            if (result != null && (result.applied.isNotEmpty() || result.dropped.isNotEmpty())) {
                val msg = "during $reason: applied=${result.applied.size} dropped=${result.dropped.size}"
                Log.i(TAG, "Pending changes $msg")
                store.recordDiagnostic("I", "pending", msg)
                // Plans/settings/pending changed: evaluate again so everything below sees the final state.
                snapshot = snapshot(true)
            }
        }

        val problem = repository.loadProblem
        if (problem != reportedLoadProblem) {
            reportedLoadProblem = problem
            if (problem != null) {
                if (failOpenProblem != null) {
                    Log.e(TAG, "Plans unreadable, protection is OFF: $problem")
                    store.recordDiagnostic("E", "fail-open", problem)
                } else {
                    Log.w(TAG, "Load problem: $problem")
                    store.recordDiagnostic("W", "load-problem", problem)
                }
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
        snapshot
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
        // Settings stays in this set so the app-picker never offers it as a blockable app.
        // Sensitive protection always takes priority over exemptions.
        packages.add("com.android.settings")
        packages.add("android")
        packages.add("com.android.systemui")
        packages.add(appContext.packageName)
        resolveDefaultActivity(pm, Intent(Settings.ACTION_SETTINGS))
            ?.activityInfo?.packageName?.let(packages::add)
        return packages
    }

    /**
     * Dynamically resolves OEM-specific Settings, package installer, and uninstaller
     * packages via PackageManager to augment [PlanEngine.SENSITIVE_BLOCKED_PACKAGES].
     *
     * Permission/role dialog controllers are resolved separately via [resolvePermissionControllerPackages]
     * so they are never permanently added to sensitive blocking.
     */
    fun resolveDynamicSensitivePackages(): Set<String> {
        val pm = appContext.packageManager
        val found = LinkedHashSet<String>()
        @Suppress("DEPRECATION")
        val uninstallAction = Intent.ACTION_UNINSTALL_PACKAGE
        val intents = listOf(
            Intent(Settings.ACTION_SETTINGS),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${appContext.packageName}")),
            Intent(Intent.ACTION_DELETE, Uri.parse("package:${appContext.packageName}")),
            Intent(uninstallAction, Uri.parse("package:${appContext.packageName}")),
            Intent(Intent.ACTION_VIEW).setDataAndType(
                Uri.parse("content://example/app.apk"),
                "application/vnd.android.package-archive"
            )
        )
        val excluded = setOf(
            appContext.packageName,
            "android",
            "com.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller"
        )
        for (intent in intents) {
            runCatching {
                resolveDefaultActivity(pm, intent)?.activityInfo?.packageName?.let { pkg ->
                    if (pkg !in excluded) found.add(pkg)
                }
                for (ri in queryActivities(pm, intent)) {
                    val pkg = ri.activityInfo?.packageName
                    if (pkg != null && pkg !in excluded) found.add(pkg)
                }
            }
        }
        return found
    }

    /**
     * Packages that host Android's runtime permission and RoleManager consent dialogs (including
     * Xiaomi's `com.lbe.security.miui` runtime permission UI). Allowed ONLY during an active
     * self-initiated dialog window started by [GuardRuntime.beginSelfSystemDialog].
     */
    fun resolvePermissionControllerPackages(): Set<String> {
        val pm = appContext.packageManager
        val found = LinkedHashSet(DEFAULT_PERMISSION_CONTROLLER_PACKAGES)
        runCatching {
            val permIntent = Intent("android.content.pm.action.REQUEST_PERMISSIONS")
            resolveDefaultActivity(pm, permIntent)?.activityInfo?.packageName?.let(found::add)
            for (ri in queryActivities(pm, permIntent)) {
                ri.activityInfo?.packageName?.let(found::add)
            }
        }
        found.remove(appContext.packageName)
        found.remove("android")
        found.remove("com.android.systemui")
        return found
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
            .sortedBy { it.normalizedLabel }
    }

    private fun queryUserLauncherApps(pm: PackageManager): List<ApplicationInfo> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return queryActivities(pm, intent)
            .map { it.activityInfo.applicationInfo }
            .filter { it.packageName != appContext.packageName }
            .distinctBy { it.packageName }
    }

    private fun queryActivities(pm: PackageManager, intent: Intent): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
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

    companion object {
        val DEFAULT_PERMISSION_CONTROLLER_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.samsung.android.permissioncontroller",
            "com.lbe.security.miui"
        )
    }
}
