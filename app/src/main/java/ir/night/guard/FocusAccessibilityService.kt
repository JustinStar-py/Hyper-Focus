package ir.night.guard

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Thin Android shell around [FocusGuardStateMachine].
 * Translates AccessibilityEvents, screen broadcasts, audio-mode callbacks, and package changes into
 * [GuardEvent]s and executes the returned [GuardEffect]s. All policy reads on the hot path are
 * lock-free and free of disk I/O.
 */
class FocusAccessibilityService : AccessibilityService() {
    private val controller by lazy { GuardRuntime.coordinator(this) }
    private val windowManager by lazy { getSystemService(WindowManager::class.java) }

    private var state = GuardState()
    private var overlay: View? = null
    private var overlayMessage: TextView? = null

    private val homeToLockEstimator = AdaptiveTimingEstimator.forHomeToLock()
    private val lockRetryEstimator = AdaptiveTimingEstimator.forLockRetry()

    @Volatile
    private var exemptions: Set<String> = emptySet()
    @Volatile
    private var dynamicSensitive: Set<String> = emptySet()
    @Volatile
    private var permissionControllers: Set<String> = PolicyCoordinator.DEFAULT_PERMISSION_CONTROLLER_PACKAGES
    @Volatile
    private var lastResolution: Long = Long.MIN_VALUE
    @Volatile
    private var packagesRefreshing: Boolean = false

    private var screenReceiverRegistered = false
    private var packageReceiverRegistered = false
    private var audioModeListener: Any? = null

    private val timers: Map<GuardTimerId, Runnable> = mapOf(
        GuardTimerId.LOCK_RETRY to Runnable {
            dispatchSafe("lockRetryTick") {
                GuardEvent.LockRetryTick(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
            }
        },
        GuardTimerId.TRAILING_REFRESH to Runnable {
            dispatchSafe("trailingRefreshTick") {
                GuardEvent.TrailingRefreshTick(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
            }
        },
        GuardTimerId.SENSITIVE_LOCK to Runnable {
            dispatchSafe("sensitiveLockTick") {
                GuardEvent.SensitiveLockTick(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
            }
        },
        GuardTimerId.CALL_CHECK to Runnable {
            dispatchSafe("callCheck") {
                GuardEvent.CallCheckTick(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
            }
        },
        GuardTimerId.VISIBLE_BOUNDARY to Runnable {
            dispatchSafe("boundaryTick") {
                GuardEvent.VisibleBoundaryTick(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
            }
        }
    )

    private fun deviceState(): GuardDeviceState {
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive == true
        return GuardDeviceState(interactive = interactive, keyguardLocked = locked, callActive = isTelephonyCallActive())
    }

    private fun isTelephonyCallActive(): Boolean {
        val audioMode = getSystemService(AudioManager::class.java)?.mode
        // Exclude MODE_IN_COMMUNICATION so VoIP apps cannot suppress strict screen lock.
        return audioMode == AudioManager.MODE_RINGTONE || audioMode == AudioManager.MODE_IN_CALL
    }

    private fun effectiveExemptions(): Set<String> {
        val cached = exemptions
        if (cached.isNotEmpty()) return cached
        return setOf("android", FocusGuardStateMachine.SYSTEM_UI_PACKAGE, "com.android.settings", packageName)
    }

    private fun policyContext(): GuardPolicyContext {
        val nowElapsed = SystemClock.elapsedRealtime()
        return GuardPolicyContext(
            snapshot = controller.snapshot(persistClock = false),
            exemptions = effectiveExemptions(),
            extraSensitivePackages = dynamicSensitive,
            selfPackage = packageName,
            adaptiveHomeToLockMs = homeToLockEstimator.currentDelayMs(),
            adaptiveLockRetryMs = lockRetryEstimator.currentDelayMs(),
            selfSystemDialogActive = GuardRuntime.isSelfSystemDialogActive(nowElapsed),
            permissionControllerPackages = permissionControllers
        )
    }

    private fun dispatchSafe(source: String, buildEvent: () -> GuardEvent) {
        try {
            if (GuardRuntime.focusService !== this) return
            val event = buildEvent()
            val ctx = policyContext()
            val (nextState, effects) = FocusGuardStateMachine.reduce(state, event, ctx)
            state = nextState
            executeEffects(effects)
        } catch (t: Throwable) {
            Log.e(TAG, "$source crashed", t)
            runCatching { controller.store.recordError(source, t) }
        }
    }

    private fun executeEffects(effects: List<GuardEffect>) {
        for (effect in effects) {
            when (effect) {
                is GuardEffect.ShowOverlay -> showOverlay(effect.until)
                GuardEffect.RemoveOverlay -> removeOverlay()
                GuardEffect.GoHome -> {
                    val sent = runCatching { performGlobalAction(GLOBAL_ACTION_HOME) }.getOrElse { t ->
                        Log.e(TAG, "performGlobalAction(HOME) threw", t)
                        runCatching { controller.store.recordError("sensitiveHome", t) }
                        false
                    }
                    Log.d(TAG, "GLOBAL_ACTION_HOME sent=$sent")
                }
                GuardEffect.LockScreen -> {
                    val sent = runCatching { performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) }.getOrElse { t ->
                        Log.e(TAG, "performGlobalAction(LOCK_SCREEN) threw", t)
                        runCatching { controller.store.recordError("performGlobalAction", t) }
                        false
                    }
                    Log.d(TAG, "GLOBAL_ACTION_LOCK_SCREEN sent=$sent")
                }
                is GuardEffect.ScheduleTimer -> {
                    val runnable = timers[effect.id] ?: continue
                    GuardRuntime.mainHandler.removeCallbacks(runnable)
                    GuardRuntime.mainHandler.postDelayed(runnable, effect.delayMs)
                }
                is GuardEffect.CancelTimer -> {
                    timers[effect.id]?.let { GuardRuntime.mainHandler.removeCallbacks(it) }
                }
                is GuardEffect.RecordLockLatency -> {
                    val updated = lockRetryEstimator.record(effect.latencyMs)
                    controller.store.adaptiveLockRetryMs = updated
                }
                is GuardEffect.RecordSensitiveHomeLatency -> {
                    val updated = homeToLockEstimator.record(effect.latencyMs)
                    controller.store.adaptiveHomeToLockMs = updated
                }
                GuardEffect.RefreshExemptionsIfNeeded -> refreshPackageCachesAsync(force = false)
                GuardEffect.TriggerBoundaryReconcile -> {
                    GuardRuntime.runPolicySafe(applicationContext, "visible-boundary") {
                        controller.reconcile("visible-boundary", forceApply = true)
                    }
                }
                is GuardEffect.LogInfo -> Log.i(TAG, effect.message)
                is GuardEffect.LogDebug -> Log.d(TAG, effect.message)
                is GuardEffect.LogWarn -> {
                    Log.w(TAG, effect.message)
                    runCatching { controller.store.recordDiagnostic("W", "focus-service", effect.message) }
                }
            }
        }
    }

    /**
     * Reads package names of currently visible interactive application windows to detect split-screen,
     * floating windows (HyperOS), and PiP. NEVER reads node text or screen content.
     */
    private fun readVisibleAppPackages(): Set<String> {
        val windowList = runCatching { windows }.getOrNull() ?: return emptySet()
        if (windowList.isEmpty()) return emptySet()
        val result = LinkedHashSet<String>()
        for (win in windowList) {
            if (win.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = runCatching { win.root }.getOrNull() ?: continue
            try {
                val pkg = root.packageName?.toString()
                if (!pkg.isNullOrBlank() &&
                    pkg != packageName &&
                    pkg !in FocusGuardStateMachine.SYSTEM_CHROME_PACKAGES
                ) {
                    result.add(pkg)
                }
            } finally {
                if (Build.VERSION.SDK_INT < 33) {
                    @Suppress("DEPRECATION")
                    runCatching { root.recycle() }
                }
            }
        }
        return result
    }

    private fun refreshPackageCachesAsync(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && (packagesRefreshing || (lastResolution != Long.MIN_VALUE && now - lastResolution < PACKAGE_CACHE_FALLBACK_MS))) {
            return
        }
        packagesRefreshing = true
        GuardRuntime.runPolicySafe(applicationContext, "refresh-package-caches") {
            try {
                exemptions = controller.safeCommunicationPackages()
                dynamicSensitive = controller.resolveDynamicSensitivePackages()
                permissionControllers = controller.resolvePermissionControllerPackages()
                lastResolution = SystemClock.elapsedRealtime()
            } finally {
                packagesRefreshing = false
            }
        }
    }

    private val screenEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> dispatchSafe("screenEvents:OFF") {
                    GuardEvent.ScreenOff(SystemClock.elapsedRealtime())
                }
                Intent.ACTION_SCREEN_ON -> dispatchSafe("screenEvents:ON") {
                    GuardEvent.ScreenOn(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
                }
                Intent.ACTION_USER_PRESENT -> dispatchSafe("screenEvents:USER_PRESENT") {
                    GuardEvent.UserPresent(SystemClock.elapsedRealtime(), System.currentTimeMillis(), deviceState())
                }
            }
        }
    }

    private val packageEvents = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Log.d(TAG, "Package event ${intent.action}; invalidating exemptions & sensitive cache")
            refreshPackageCachesAsync(force = true)
        }
    }

    private fun registerAudioModeListener() {
        if (Build.VERSION.SDK_INT < 31 || audioModeListener != null) return
        runCatching {
            val audio = getSystemService(AudioManager::class.java) ?: return
            audioModeListener = Api31AudioMode.register(audio, mainExecutor) {
                dispatchSafe("audioModeChanged") {
                    GuardEvent.CallModeChanged(
                        SystemClock.elapsedRealtime(),
                        System.currentTimeMillis(),
                        deviceState()
                    )
                }
            }
        }.onFailure { Log.w(TAG, "Failed to register AudioManager OnModeChangedListener", it) }
    }

    private fun unregisterAudioModeListener() {
        if (Build.VERSION.SDK_INT < 31) return
        val listener = audioModeListener ?: return
        audioModeListener = null
        runCatching {
            getSystemService(AudioManager::class.java)?.let { Api31AudioMode.unregister(it, listener) }
        }.onFailure { Log.w(TAG, "Failed to unregister AudioManager OnModeChangedListener", it) }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            Log.i(TAG, "FocusAccessibilityService connected")
            GuardRuntime.logLastProcessExit(applicationContext)
            GuardRuntime.focusService = this
            homeToLockEstimator.restore(controller.store.adaptiveHomeToLockMs)
            lockRetryEstimator.restore(controller.store.adaptiveLockRetryMs)
            refreshPackageCachesAsync(force = true)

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
            if (!packageReceiverRegistered) {
                val pkgFilter = IntentFilter().apply {
                    addAction(Intent.ACTION_PACKAGE_ADDED)
                    addAction(Intent.ACTION_PACKAGE_REMOVED)
                    addAction(Intent.ACTION_PACKAGE_REPLACED)
                    addAction(Intent.ACTION_PACKAGE_CHANGED)
                    addDataScheme("package")
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(packageEvents, pkgFilter, RECEIVER_NOT_EXPORTED)
                } else {
                    registerReceiver(packageEvents, pkgFilter)
                }
                packageReceiverRegistered = true
            }
            registerAudioModeListener()
            GuardRuntime.runPolicySafe(applicationContext, "focus-service-connected") {
                controller.reconcile("focus-service-connected", forceApply = true)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onServiceConnected crashed", t)
            runCatching { controller.store.recordError("onServiceConnected", t) }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                val pkg = event.packageName?.toString() ?: return
                val cls = event.className?.toString()
                val isOwnOverlay = pkg == packageName && overlay != null && cls != MainActivity::class.java.name
                // If the user leaves our app and the permission/role dialog for any other app,
                // immediately close the temporary self-initiated dialog window.
                if (!isOwnOverlay &&
                    pkg != packageName &&
                    pkg !in FocusGuardStateMachine.SYSTEM_CHROME_PACKAGES &&
                    pkg !in permissionControllers &&
                    GuardRuntime.isSelfSystemDialogActive()
                ) {
                    GuardRuntime.endSelfSystemDialog()
                }
                dispatchSafe("onAccessibilityEvent:state") {
                    GuardEvent.WindowChanged(
                        pkg = pkg,
                        cls = cls,
                        isOwnOverlay = isOwnOverlay,
                        visibleAppPackages = readVisibleAppPackages(),
                        nowElapsed = SystemClock.elapsedRealtime(),
                        nowWall = System.currentTimeMillis(),
                        device = deviceState()
                    )
                }
            }
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                val visible = readVisibleAppPackages()
                if (visible == state.visibleAppPackages) return
                dispatchSafe("onAccessibilityEvent:windows") {
                    GuardEvent.WindowsUpdated(
                        visibleAppPackages = visible,
                        nowElapsed = SystemClock.elapsedRealtime(),
                        nowWall = System.currentTimeMillis(),
                        device = deviceState()
                    )
                }
            }
        }
    }

    fun refresh(afterWake: Boolean = false) {
        dispatchSafe("refresh") {
            GuardEvent.Refresh(
                nowElapsed = SystemClock.elapsedRealtime(),
                nowWall = System.currentTimeMillis(),
                device = deviceState(),
                visibleAppPackages = readVisibleAppPackages(),
                afterWake = afterWake
            )
        }
    }

    private fun showOverlay(until: java.time.Instant?) {
        val pillText = until?.let { "تا ساعت ${clock(it)}" } ?: "در زمان تمرکز"
        overlayMessage?.text = pillText
        if (overlay != null || windowManager == null) return

        val theme = PixelTheme(controller.store.themeMode == GuardStore.THEME_LIGHT)
        fun dp(n: Int) = dpOf(n)

        fun overlayButton(title: String, primary: Boolean, onClick: () -> Unit): Button = Button(this).apply {
            text = title
            textSize = 15.5f
            isAllCaps = false
            typeface = Typeface.DEFAULT_BOLD
            minimumHeight = dp(52)
            stateListAnimator = null
            setPadding(dp(20), dp(12), dp(20), dp(12))
            val fg = if (primary) theme.onAccent else theme.ink
            val bg = if (primary) theme.accent else theme.surfaceElevated
            setTextColor(fg)
            val base = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(Radius.MD).toFloat()
                if (!primary) setStroke(dp(1), theme.borderStrong)
            }
            val mask = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(Radius.MD).toFloat()
            }
            val rippleColor = withAlpha(if (primary) theme.onAccent else theme.accent, 0x33)
            background = RippleDrawable(ColorStateList.valueOf(rippleColor), base, mask)
            setOnClickListener { onClick() }
        }

        val cardPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(28), dp(24), dp(24))
            background = GradientDrawable().apply {
                setColor(theme.surface)
                cornerRadius = dp(Radius.LG).toFloat()
                setStroke(dp(1), theme.borderStrong)
            }

            // Crisp pixel-lock medallion
            val artFrame = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    setColor(theme.inset)
                    cornerRadius = dp(Radius.LG).toFloat()
                    setStroke(dp(1), theme.border)
                }
                setPadding(dp(14), dp(14), dp(14), dp(14))
                addView(
                    ImageView(context).apply {
                        setImageResource(R.drawable.pixel_lock)
                        drawable?.mutate()?.setFilterBitmap(false)
                    },
                    FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER)
                )
            }
            addView(artFrame, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(18) })

            addView(TextView(context).apply {
                text = "وقتِ تمرکز"
                textSize = 26f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(theme.ink)
            })

            // Release time pill badge with tabular numerals and pixel lock icon
            val pill = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(6), dp(14), dp(6))
                background = GradientDrawable().apply {
                    setColor(theme.accentContainer)
                    cornerRadius = dp(Radius.PILL).toFloat()
                    setStroke(dp(1), withAlpha(theme.accent, 0x66))
                }
                runCatching { getDrawable(R.drawable.ic_lock_sm)?.mutate() }.getOrNull()?.let { d ->
                    d.setTint(theme.accent)
                    addView(ImageView(context).apply { setImageDrawable(d) }, LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                        marginEnd = dp(6)
                    })
                }
                addView(TextView(context).apply {
                    overlayMessage = this
                    text = pillText
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    fontFeatureSettings = "tnum"
                    setTextColor(theme.accent)
                })
            }
            addView(pill, LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(10)
                bottomMargin = dp(14)
            })

            addView(TextView(context).apply {
                text = "این برنامه در بازهٔ تمرکز محدود است."
                textSize = 14.5f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 1.35f)
                setTextColor(theme.subtle)
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(24) })

            addView(
                overlayButton("بازگشت به خانه", primary = true) { performGlobalAction(GLOBAL_ACTION_HOME) },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }
            )
            addView(
                overlayButton("بازکردن هایپر فوکوس", primary = false) {
                    runCatching {
                        startActivity(
                            Intent(this@FocusAccessibilityService, MainActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                },
                LinearLayout.LayoutParams(-1, -2)
            )
        }

        val content = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setBackgroundColor(theme.background)
            setPadding(dp(24), dp(32), dp(24), dp(32))
            val widthPx = resources.displayMetrics.widthPixels
            val cardW = if (widthPx > dp(428)) dp(380) else FrameLayout.LayoutParams.MATCH_PARENT
            addView(cardPanel, FrameLayout.LayoutParams(cardW, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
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
        runCatching { windowManager?.addView(content, params) }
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
        runCatching { windowManager?.removeViewImmediate(content) }
            .onSuccess { Log.d(TAG, "Overlay removed") }
            .onFailure { t -> Log.e(TAG, "Failed to remove overlay", t) }
    }

    private fun cancelAllTimers() {
        for (runnable in timers.values) {
            GuardRuntime.mainHandler.removeCallbacks(runnable)
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "FocusAccessibilityService interrupted")
        cancelAllTimers()
        state = state.copy(
            overlayVisible = false,
            lockRetryCount = 0,
            lockRetryScheduled = false,
            trailingRefreshScheduled = false,
            sensitiveSequenceActive = false,
            sensitiveAttempts = 0
        )
        removeOverlay()
    }

    override fun onDestroy() {
        Log.w(TAG, "FocusAccessibilityService destroyed")
        cancelAllTimers()
        unregisterAudioModeListener()
        if (GuardRuntime.focusService === this) {
            GuardRuntime.focusService = null
            val app = applicationContext
            GuardRuntime.runPolicySafe(app, "focus-service-destroy") {
                if (GuardRuntime.focusService == null) {
                    val snapshot = controller.snapshot()
                    if (!snapshot.muteMessagesActive) {
                        MessageQuietMode.reconcile(app, controller.store, muteActive = false)
                    } else {
                        Log.i(TAG, "Preserving MessageQuietMode across FocusAccessibilityService destroy (mute window active)")
                    }
                    GuardHeartbeat.onAccessibilityDisconnected(app, snapshot)
                }
            }
        }
        removeOverlay()
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenEvents) }
                .onFailure { Log.w(TAG, "Failed to unregister screenEvents", it) }
            screenReceiverRegistered = false
        }
        if (packageReceiverRegistered) {
            runCatching { unregisterReceiver(packageEvents) }
                .onFailure { Log.w(TAG, "Failed to unregister packageEvents", it) }
            packageReceiverRegistered = false
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardPolicy"
        // Fallback TTL in case default dialer/SMS role changes without a package broadcast.
        private const val PACKAGE_CACHE_FALLBACK_MS = 5L * 60_000L
    }
}

/** Isolates API 31+ AudioManager.OnModeChangedListener so ART on API 29-30 never verifies it. */
@android.annotation.TargetApi(31)
private object Api31AudioMode {
    fun register(
        audio: AudioManager,
        executor: java.util.concurrent.Executor,
        onChanged: () -> Unit
    ): Any {
        val listener = AudioManager.OnModeChangedListener { _ -> onChanged() }
        audio.addOnModeChangedListener(executor, listener)
        return listener
    }

    fun unregister(audio: AudioManager, token: Any) {
        val listener = token as? AudioManager.OnModeChangedListener ?: return
        audio.removeOnModeChangedListener(listener)
    }
}
