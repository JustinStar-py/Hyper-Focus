// Sonnet 5.5 — Hyper Focus 0.3.7 service batch ("batch 3"), 2026-12-14 ~18:01 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See README-037-batch3.md in this directory for the patches and notes.
// This file: FocusAccessibilityService.kt — full replacement.
//  - Single decision source: decide() builds the Decision for refresh() and
//    lockRetryTick; the "sensitive first, exemption never overrides it" rule
//    lives there and in display().
//  - GO_HOME sequence: overlay up, then HOME, then LOCK after 300ms
//    (HOME_TO_LOCK_DELAY_MS), up to 3 attempts with state checks. A NORMAL
//    refresh (launcher coming forward) does NOT cancel the sequence — only
//    SCREEN_OFF, a call, a locked keyguard or the end of protection does.
//    After HOME, the sensitive package name is cleared from foregroundPackage
//    and lastRealAppPackage, so a late launcher event cannot re-decide on
//    Settings.
//  - lockRetryTick no longer measures only strictPhoneLockActive; without
//    that it stopped immediately for a sensitive package without strict lock
//    and the open/close loop stayed.
//  - onDestroy uses muteMessagesActive (batch 2b fix, applied here).
//  - No references to isResumed or settingsGraceUntil.
//  - removeOverlay is NOT called after performGlobalAction (overlay stays
//    until ACTION_SCREEN_OFF); two exceptions added: NORMAL during a sequence
//    keeps the overlay, SCREEN_OFF cancels the sequence too.
//  - isTelephonyCallActive unchanged (MODE_IN_COMMUNICATION excluded
//    deliberately).
// FEREYDOUN'S VERIFICATION (2026-12-14):
//  - snapshot.isSensitivePackage(pkg) EXISTS in batch-1 PlanEngine (line 173).
//  - snapshot.display(pkg, exempt) exists (batch 1, now returning GO_HOME for
//    sensitive packages — see README-037-batch3.md patch 1).
//  - HOME_TO_LOCK_DELAY_MS = 300L is Sonnet's UNTESTED guess (HOME is
//    key-injected, LOCK is direct, so without a gap LOCK might win) — tune on
//    a real device from the sinceWakeMs logs.
package ir.night.guard

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class FocusAccessibilityService : AccessibilityService() {
    private val controller by lazy { GuardRuntime.coordinator(this) }
    private val windows by lazy { getSystemService(WindowManager::class.java) }

    // Raw latest window event package vs. last non-system-chrome real app package.
    private var foregroundPackage: String? = null
    private var lastRealAppPackage: String? = null
    private var lastRealAppEventElapsed: Long = 0L
    private var wakeRelockPending: Boolean = false
    private var wakeAnchorElapsed: Long = 0L
    private var wakeTriggerSource: String = "none"
    private var overlay: View? = null

    @Volatile
    private var exemptions: Set<String> = emptySet()
    @Volatile
    private var lastResolution: Long = Long.MIN_VALUE
    @Volatile
    private var exemptionsRefreshing: Boolean = false
    private var screenReceiverRegistered = false
    private var lastLockAttempt = -1_000L
    private var lockRetryCount = 0
    private var sensitiveAttempts = 0

    /** What to do for the current window. Built in one place so refresh() and the retry tick agree. */
    private class Decision(
        val pkg: String?,
        val sensitive: Boolean,
        val exempt: Boolean,
        val display: FocusDisplay
    )

    private fun decide(snapshot: ProtectionSnapshot, afterWake: Boolean): Decision {
        val strict = snapshot.strictPhoneLockActive
        val pkg = resolveDecidingPackage(strict, afterWake)
        // RULE: the sensitive check comes first; an exemption can never apply to a sensitive package
        // while sensitive protection is on. (With protection off the package is simply not sensitive,
        // so Settings stays usable.)
        val sensitive = snapshot.isSensitivePackage(pkg)
        val exempt = !sensitive && isExemptWindow(pkg, strict)
        return Decision(pkg, sensitive, exempt, snapshot.display(pkg, exempt))
    }

    private val boundaryTick = Runnable {
        try {
            boundaryAt = null
            Log.i(TAG, "visible-boundary tick fired")
            refresh()
            GuardRuntime.runPolicySafe(applicationContext, "visible-boundary") {
                controller.reconcile("visible-boundary", forceApply = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "boundaryTick crashed", t)
            runCatching { controller.store.recordError("boundaryTick", t) }
        }
    }
    private var boundaryAt: Long? = null

    private val callCheck = Runnable {
        try {
            refresh()
        } catch (t: Throwable) {
            Log.e(TAG, "callCheck crashed", t)
            runCatching { controller.store.recordError("callCheck", t) }
        }
    }

    private val trailingRefreshTick = Runnable {
        try {
            Log.d(TAG, "trailingRefreshTick evaluating coalesced refresh")
            refresh(afterWake = wakeRelockPending)
        } catch (t: Throwable) {
            Log.e(TAG, "trailingRefreshTick crashed", t)
            runCatching { controller.store.recordError("trailingRefreshTick", t) }
        }
    }

    private val lockRetryTick: Runnable = Runnable {
        try {
            if (GuardRuntime.focusService !== this) return@Runnable
            val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
            val callActive = isTelephonyCallActive()
            if (locked || !interactive || callActive) {
                Log.d(TAG, "lockRetry stopped: locked=$locked interactive=$interactive callActive=$callActive")
                cancelLockRetries()
                return@Runnable
            }
            val snapshot = controller.snapshot(persistClock = false)
            val now = SystemClock.elapsedRealtime()
            val d = decide(snapshot, afterWake = wakeRelockPending)
            if (d.display != FocusDisplay.LOCK_SCREEN) {
                // Exempt app came forward, session ended, or a sensitive package took over (GO_HOME path).
                Log.d(TAG, "lockRetry stopped: display=${d.display} deciding=${d.pkg}")
                cancelLockRetries()
                refresh()
                return@Runnable
            }
            if (lockRetryCount >= MAX_LOCK_RETRIES) {
                Log.w(TAG, "lockRetry exhausted ($MAX_LOCK_RETRIES); keeping cover-first overlay active")
                showOverlay(snapshot.release(d.pkg))
                return@Runnable
            }
            lockRetryCount += 1
            showOverlay(snapshot.release(d.pkg))
            lastLockAttempt = now
            val sent = runCatching { performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }.getOrElse { t ->
                Log.e(TAG, "performGlobalAction threw on retry #$lockRetryCount", t)
                runCatching { controller.store.recordError("lockRetry", t) }
                false
            }
            Log.i(
                TAG,
                "lockRetry #$lockRetryCount: sent=$sent deciding=${d.pkg} fg=$foregroundPackage " +
                    "lastReal=$lastRealAppPackage trigger=$wakeTriggerSource sinceWakeMs=${sinceWakeMs(now)}"
            )
            if (lockRetryCount < MAX_LOCK_RETRIES) {
                GuardRuntime.mainHandler.postDelayed(lockRetryTick, LOCK_RETRY_DELAY_MS)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "lockRetryTick crashed", t)
            runCatching { controller.store.recordError("lockRetryTick", t) }
        }
    }

    /**
     * Second half of the sensitive-package sequence (HOME has already been sent): lock the screen and
     * verify it landed. Not cancelled by a NORMAL refresh (the launcher coming forward after HOME is
     * expected); only by screen off, an active call, a locked keyguard or the end of protection.
     */
    private val sensitiveLockTick: Runnable = Runnable {
        try {
            if (GuardRuntime.focusService !== this) return@Runnable
            val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
            if (locked || !interactive || isTelephonyCallActive()) {
                Log.d(TAG, "sensitiveLock done/stopped: locked=$locked interactive=$interactive")
                sensitiveAttempts = 0
                return@Runnable
            }
            val snapshot = controller.snapshot(persistClock = false)
            if (!snapshot.sensitiveProtectionActive) {
                sensitiveAttempts = 0
                refresh()
                return@Runnable
            }
            if (sensitiveAttempts >= MAX_LOCK_RETRIES) {
                // Leave the user on the home screen; the next sensitive window starts a fresh sequence.
                Log.w(TAG, "sensitiveLock exhausted ($MAX_LOCK_RETRIES)")
                sensitiveAttempts = 0
                return@Runnable
            }
            sensitiveAttempts += 1
            lastLockAttempt = SystemClock.elapsedRealtime()
            val sent = runCatching { performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }.getOrElse { t ->
                Log.e(TAG, "sensitive lock threw on attempt #$sensitiveAttempts", t)
                runCatching { controller.store.recordError("sensitiveLock", t) }
                false
            }
            Log.i(TAG, "sensitiveLock #$sensitiveAttempts: sent=$sent fg=$foregroundPackage")
            GuardRuntime.mainHandler.postDelayed(sensitiveLockTick, LOCK_RETRY_DELAY_MS)
        } catch (t: Throwable) {
            Log.e(TAG, "sensitiveLockTick crashed", t)
            runCatching { controller.store.recordError("sensitiveLockTick", t) }
        }
    }

    private fun cancelLockRetries() {
        GuardRuntime.mainHandler.removeCallbacks(lockRetryTick)
        GuardRuntime.mainHandler.removeCallbacks(trailingRefreshTick)
        lockRetryCount = 0
    }

    private fun sensitiveSequenceActive() = GuardRuntime.mainHandler.hasCallbacks(sensitiveLockTick)

    private fun cancelSensitiveSequence() {
        GuardRuntime.mainHandler.removeCallbacks(sensitiveLockTick)
        sensitiveAttempts = 0
    }

    /** HOME first so that unlocking later lands on the launcher, not back in Settings. Then LOCK. */
    private fun startSensitiveSequence(pkg: String?) {
        sensitiveAttempts = 0
        val sent = runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }.getOrElse { t ->
            Log.e(TAG, "performGlobalAction(HOME) threw", t)
            runCatching { controller.store.recordError("sensitiveHome", t) }
            false
        }
        Log.i(TAG, "sensitive GO_HOME dispatched: sent=$sent pkg=$pkg")
        // Forget the stale sensitive window. If the launcher event is late, a screen-off/unlock in
        // between must not decide on Settings again.
        if (lastRealAppPackage == pkg) lastRealAppPackage = null
        if (foregroundPackage == pkg) foregroundPackage = null
        GuardRuntime.mainHandler.postDelayed(sensitiveLockTick, HOME_TO_LOCK_DELAY_MS)
    }

    private fun sinceWakeMs(now: Long): Long =
        if (wakeAnchorElapsed > 0L) (now - wakeAnchorElapsed).coerceAtLeast(0L) else -1L

    private fun isTelephonyCallActive(): Boolean {
        val audioMode = getSystemService(AudioManager::class.java)?.mode
        // Exclude MODE_IN_COMMUNICATION so VoIP apps cannot suppress strict screen lock.
        return audioMode == AudioManager.MODE_RINGTONE || audioMode == AudioManager.MODE_IN_CALL
    }

    private fun scheduleVisibleBoundary(next: Long?) {
        if (next == boundaryAt) return
        GuardRuntime.mainHandler.removeCallbacks(boundaryTick)
        boundaryAt = next
        if (next != null) {
            val delay = (next - System.currentTimeMillis() + BOUNDARY_GRACE_MS).coerceAtLeast(MIN_BOUNDARY_DELAY_MS)
            GuardRuntime.mainHandler.postDelayed(boundaryTick, delay)
        }
    }

    private fun refreshExemptionsAsync(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && (exemptionsRefreshing || (lastResolution != Long.MIN_VALUE && now - lastResolution < EXEMPTION_CACHE_MS))) {
            return
        }
        exemptionsRefreshing = true
        GuardRuntime.runPolicySafe(applicationContext, "refresh-exemptions") {
            try {
                exemptions = controller.safeCommunicationPackages()
                lastResolution = SystemClock.elapsedRealtime()
            } finally {
                exemptionsRefreshing = false
            }
        }
    }

    private fun effectiveExemptions(): Set<String> {
        val cached = exemptions
        if (cached.isNotEmpty()) return cached
        return setOf("android", SYSTEM_UI_PACKAGE, "com.android.settings", packageName)
    }

    /**
     * Resolve the package to evaluate against policy:
     * - Ignore system-chrome packages (SystemUI / android) in favor of lastRealAppPackage so
     *   stale SystemUI after unlock or closing the shade over a blocked app cannot bypass enforcement.
     */
    private fun resolveDecidingPackage(strictSession: Boolean, afterWake: Boolean): String? {
        val fg = foregroundPackage
        if (fg != null && fg !in SYSTEM_CHROME_PACKAGES) {
            return fg
        }
        if ((afterWake || wakeRelockPending) && lastRealAppPackage != null) {
            return lastRealAppPackage
        }
        return lastRealAppPackage ?: if (strictSession) null else fg
    }

    /** Callers must check the sensitive rule first (see decide()); this only answers "is it exempt?". */
    private fun isExemptWindow(decidingPackage: String?, strictSession: Boolean): Boolean {
        val currentExemptions = effectiveExemptions()
        if (decidingPackage == packageName) return true
        return if (strictSession) {
            // In strict mode: null (e.g. first wake after 23:00 start while screen was off) is NOT exempt.
            // Exempt only if the last real app (or fresh post-wake real app) is explicitly exempt
            // (dialer, SMS, alarm, Settings safety hatch while sensitive protection is off).
            decidingPackage != null &&
                decidingPackage !in SYSTEM_CHROME_PACKAGES &&
                decidingPackage in currentExemptions
        } else {
            // Non-strict mode: unknown package stays normal; a known blocked lastRealAppPackage
            // keeps its overlay even when SystemUI shade opens/closes over it.
            decidingPackage == null || decidingPackage in currentExemptions
        }
    }

    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            try {
                val now = SystemClock.elapsedRealtime()
                when (intent.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        // Do NOT clear foregroundPackage or lastRealAppPackage; preserve last real app
                        // and arm wakeRelockPending for the next unlock.
                        Log.i(
                            TAG,
                            "ACTION_SCREEN_OFF: fg=$foregroundPackage lastReal=$lastRealAppPackage " +
                                "trigger=$wakeTriggerSource relockLatencyMs=${sinceWakeMs(now)}"
                        )
                        wakeRelockPending = true
                        wakeAnchorElapsed = 0L
                        wakeTriggerSource = "none"
                        cancelLockRetries()
                        cancelSensitiveSequence()
                        scheduleVisibleBoundary(null)
                        GuardRuntime.mainHandler.removeCallbacks(callCheck)
                        removeOverlay()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        Log.d(TAG, "ACTION_SCREEN_ON: fg=$foregroundPackage lastReal=$lastRealAppPackage")
                        refresh(afterWake = true)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        if (wakeAnchorElapsed == 0L) {
                            wakeAnchorElapsed = now
                            wakeTriggerSource = "USER_PRESENT"
                        }
                        wakeRelockPending = true
                        Log.i(
                            TAG,
                            "ACTION_USER_PRESENT: fg=$foregroundPackage lastReal=$lastRealAppPackage " +
                                "trigger=$wakeTriggerSource lastRealAgeMs=${if (lastRealAppEventElapsed > 0L) now - lastRealAppEventElapsed else -1L}"
                        )
                        refresh(afterWake = true)
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "screenEvents receiver crashed for ${intent.action}", t)
                runCatching { controller.store.recordError("screenEvents:${intent.action}", t) }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            Log.i(TAG, "FocusAccessibilityService connected")
            GuardRuntime.logLastProcessExit(applicationContext)
            GuardRuntime.focusService = this
            refreshExemptionsAsync(force = true)
            if (!screenReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(screenEvents, filter, RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(screenEvents, filter)
                }
                screenReceiverRegistered = true
            }
            GuardRuntime.runPolicySafe(applicationContext, "focus-service-connected") {
                controller.reconcile("focus-service-connected", forceApply = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onServiceConnected crashed", t)
            runCatching { controller.store.recordError("onServiceConnected", t) }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        try {
            if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
            val pkg = event.packageName?.toString() ?: return
            val cls = event.className?.toString()
            // Ignore the service's own overlay events while keeping MainActivity visible.
            if (pkg == packageName && overlay != null && cls != MainActivity::class.java.name) return
            val now = SystemClock.elapsedRealtime()
            foregroundPackage = pkg
            if (pkg !in SYSTEM_CHROME_PACKAGES) {
                lastRealAppPackage = pkg
                lastRealAppEventElapsed = now
            }
            // Second wake-relock trigger: if keyguard is already open while wakeRelockPending is armed,
            // do not wait for ACTION_USER_PRESENT to arrive.
            val keyguardOpen = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false
            var triggerAfterWake = false
            if (wakeRelockPending && keyguardOpen) {
                if (wakeAnchorElapsed == 0L) {
                    wakeAnchorElapsed = now
                    wakeTriggerSource = "WINDOW_OPEN"
                    Log.i(TAG, "wake-window-trigger: pkg=$pkg cls=$cls lastReal=$lastRealAppPackage")
                }
                triggerAfterWake = true
                if (pkg !in SYSTEM_CHROME_PACKAGES && now - wakeAnchorElapsed > FRESH_WAKE_EVENT_MS) {
                    wakeRelockPending = false
                }
            }
            Log.d(
                TAG,
                "windowEvent: pkg=$pkg cls=$cls lastReal=$lastRealAppPackage " +
                    "keyguardOpen=$keyguardOpen wakePending=$wakeRelockPending"
            )
            refresh(afterWake = triggerAfterWake || wakeRelockPending)
        } catch (t: Throwable) {
            Log.e(TAG, "onAccessibilityEvent crashed", t)
            runCatching { controller.store.recordError("onAccessibilityEvent", t) }
        }
    }

    fun refresh(afterWake: Boolean = false) {
        try {
            if (GuardRuntime.focusService !== this) return
            val snapshot = controller.snapshot(persistClock = false)
            val session = snapshot.phoneLockActive
            val strictSession = snapshot.strictPhoneLockActive
            val now = SystemClock.elapsedRealtime()
            val d = decide(snapshot, afterWake)
            val selectedBlocked = d.pkg in snapshot.blockedPackages
            val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
            val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
            val callActive = isTelephonyCallActive()
            scheduleVisibleBoundary(if (interactive) snapshot.nextBoundary?.toEpochMilli() else null)
            GuardRuntime.mainHandler.removeCallbacks(callCheck)
            if (interactive && !locked && callActive && (session || selectedBlocked || d.sensitive)) {
                // A call can end without changing the foreground window.
                GuardRuntime.mainHandler.postDelayed(callCheck, 2_000L)
            }
            if (locked || !interactive || callActive) {
                cancelLockRetries()
                cancelSensitiveSequence()
                removeOverlay()
                return
            }
            // Refresh exemption cache off-thread so the unlock hot path does zero PackageManager IPC.
            refreshExemptionsAsync(force = false)
            Log.d(
                TAG,
                "refresh: display=${d.display} session=$session strict=$strictSession selectedBlocked=$selectedBlocked " +
                    "sensitive=${d.sensitive} sensitiveProtection=${snapshot.sensitiveProtectionActive} " +
                    "exempt=${d.exempt} deciding=${d.pkg} fg=$foregroundPackage lastReal=$lastRealAppPackage " +
                    "afterWake=$afterWake wakePending=$wakeRelockPending trigger=$wakeTriggerSource"
            )
            when (d.display) {
                FocusDisplay.NORMAL -> {
                    // Removal rule: exempt app came forward or session ended -> remove overlay and stop retries.
                    wakeRelockPending = false
                    cancelLockRetries()
                    // A HOME->LOCK sequence in flight keeps its cover until the lock lands (or SCREEN_OFF).
                    if (!sensitiveSequenceActive()) removeOverlay()
                }
                FocusDisplay.OVERLAY -> {
                    wakeRelockPending = false
                    cancelLockRetries()
                    showOverlay(snapshot.release(d.pkg))
                }
                FocusDisplay.GO_HOME -> {
                    // Cover first, then HOME, then LOCK. Locking alone would bring the user back
                    // into Settings/Play at the next unlock and the relock loop would never end.
                    showOverlay(snapshot.release(d.pkg))
                    cancelLockRetries()
                    if (!sensitiveSequenceActive()) startSensitiveSequence(d.pkg)
                }
                FocusDisplay.LOCK_SCREEN -> {
                    // Cover-first: block touches immediately; keep overlay up until ACTION_SCREEN_OFF
                    // (or until NORMAL/callActive removes it).
                    showOverlay(snapshot.release(d.pkg))
                    val elapsedSinceLast = now - lastLockAttempt
                    if (elapsedSinceLast >= LOCK_MIN_GAP_MS) {
                        lastLockAttempt = now
                        lockRetryCount = 0
                        GuardRuntime.mainHandler.removeCallbacks(lockRetryTick)
                        GuardRuntime.mainHandler.removeCallbacks(trailingRefreshTick)
                        val sent = runCatching { performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }.getOrElse { t ->
                            Log.e(TAG, "performGlobalAction threw", t)
                            runCatching { controller.store.recordError("performGlobalAction", t) }
                            false
                        }
                        Log.i(
                            TAG,
                            "LOCK_SCREEN dispatched: sent=$sent deciding=${d.pkg} trigger=$wakeTriggerSource " +
                                "afterWake=$afterWake sinceWakeMs=${sinceWakeMs(now)}"
                        )
                        // Always schedule a state-checked retry because performGlobalAction()==true
                        // only means dispatched, not that the screen actually locked.
                        GuardRuntime.mainHandler.postDelayed(lockRetryTick, LOCK_RETRY_DELAY_MS)
                    } else {
                        // Coalesce throttled refresh into a trailing evaluation while overlay stays up.
                        val remaining = (LOCK_MIN_GAP_MS - elapsedSinceLast).coerceAtLeast(25L)
                        if (!GuardRuntime.mainHandler.hasCallbacks(lockRetryTick) &&
                            !GuardRuntime.mainHandler.hasCallbacks(trailingRefreshTick)
                        ) {
                            GuardRuntime.mainHandler.postDelayed(trailingRefreshTick, remaining)
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "refresh() crashed", t)
            runCatching { controller.store.recordError("refresh", t) }
        }
    }

    private var overlayMessage: TextView? = null

    private fun showOverlay(until: java.time.Instant?) {
        val message = until?.let { "این برنامه تا ساعت ${clock(it)} محدود است." }
            ?: "این برنامه در زمان تمرکز محدود است."
        overlayMessage?.text = message
        if (overlay != null || windows == null) return
        val content = LinearLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(32, 24, 32, 24)
            setBackgroundColor(Color.rgb(12, 16, 24))
            addView(TextView(context).apply {
                text = "وقتِ تمرکز"
                textSize = 34f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            })
            addView(TextView(context).apply {
                overlayMessage = this
                text = message
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(190, 204, 221))
                setPadding(0, 12, 0, 28)
            })
            addView(Button(context).apply {
                text = "خانه"
                setOnClickListener { performGlobalAction(GLOBAL_ACTION_HOME) }
            })
            addView(Button(context).apply {
                text = "بازکردن هایپر فوکوس"
                setOnClickListener {
                    runCatching {
                        startActivity(
                            Intent(this@FocusAccessibilityService, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            })
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            if (Build.VERSION.SDK_INT >= 30) {
                fitInsetsTypes = 0
            }
        }
        runCatching { windows?.addView(content, params) }
            .onSuccess {
                overlay = content
                Log.d(TAG, "Overlay shown")
            }
            .onFailure { t ->
                Log.e(TAG, "Failed to add overlay", t)
                runCatching { controller.store.recordError("showOverlay", t) }
            }
    }

    private fun removeOverlay() {
        val content = overlay ?: return
        overlayMessage = null
        overlay = null
        runCatching { windows?.removeViewImmediate(content) }
            .onSuccess { Log.d(TAG, "Overlay removed") }
            .onFailure { t -> Log.e(TAG, "Failed to remove overlay", t) }
    }

    override fun onInterrupt() {
        Log.w(TAG, "FocusAccessibilityService interrupted")
        cancelLockRetries()
        cancelSensitiveSequence()
        removeOverlay()
    }

    override fun onDestroy() {
        Log.w(TAG, "FocusAccessibilityService destroyed")
        cancelLockRetries()
        cancelSensitiveSequence()
        scheduleVisibleBoundary(null)
        GuardRuntime.mainHandler.removeCallbacks(callCheck)
        if (GuardRuntime.focusService === this) {
            GuardRuntime.focusService = null
            val app = applicationContext
            GuardRuntime.runPolicySafe(app, "focus-service-destroy") {
                if (GuardRuntime.focusService == null) {
                    // Zen is decoupled from AccessibilityService liveness: keep it while a mute window
                    // is active (muteMessagesActive, not strictFocusActive: non-strict plans mute too).
                    val muteActive = controller.snapshot().muteMessagesActive
                    if (!muteActive) {
                        MessageQuietMode.reconcile(app, controller.store, muteActive = false)
                    } else {
                        Log.i(TAG, "Preserving MessageQuietMode across FocusAccessibilityService destroy (mute window active)")
                    }
                }
            }
        }
        removeOverlay()
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenEvents) }
                .onFailure { Log.w(TAG, "Failed to unregister screenEvents", it) }
            screenReceiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardPolicy"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private val SYSTEM_CHROME_PACKAGES = setOf(SYSTEM_UI_PACKAGE, "android")
        private const val EXEMPTION_CACHE_MS = 30_000L
        private const val FRESH_WAKE_EVENT_MS = 300L
        private const val LOCK_MIN_GAP_MS = 250L
        private const val LOCK_RETRY_DELAY_MS = 285L
        private const val HOME_TO_LOCK_DELAY_MS = 300L   // tune on a real device (HOME is key-injected, LOCK is direct)
        private const val MAX_LOCK_RETRIES = 3
        private const val BOUNDARY_GRACE_MS = 250L
        private const val MIN_BOUNDARY_DELAY_MS = 250L
    }
}
