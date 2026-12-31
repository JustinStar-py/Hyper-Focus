package ir.night.guard

import java.time.Instant

enum class GuardTimerId {
    LOCK_RETRY,
    TRAILING_REFRESH,
    SENSITIVE_LOCK,
    CALL_CHECK,
    VISIBLE_BOUNDARY
}

data class GuardDeviceState(
    val interactive: Boolean,
    val keyguardLocked: Boolean,
    val callActive: Boolean
)

data class GuardPolicyContext(
    val snapshot: ProtectionSnapshot,
    val exemptions: Set<String>,
    val extraSensitivePackages: Set<String>,
    val selfPackage: String,
    val adaptiveHomeToLockMs: Long = AdaptiveTimingEstimator.DEFAULT_HOME_TO_LOCK_MS,
    val adaptiveLockRetryMs: Long = AdaptiveTimingEstimator.DEFAULT_LOCK_RETRY_MS,
    /** True only while Hyper Focus itself has a runtime permission or RoleManager dialog open. */
    val selfSystemDialogActive: Boolean = false,
    val permissionControllerPackages: Set<String> = emptySet()
)

data class GuardState(
    val foregroundPackage: String? = null,
    val lastRealAppPackage: String? = null,
    val lastRealAppEventElapsed: Long = 0L,
    val visibleAppPackages: Set<String> = emptySet(),
    val wakeRelockPending: Boolean = false,
    val wakeAnchorElapsed: Long = 0L,
    val wakeTriggerSource: String = "none",
    val overlayVisible: Boolean = false,
    val lastLockAttemptElapsed: Long = -1_000L,
    val lockRetryCount: Int = 0,
    val lockRetryScheduled: Boolean = false,
    val trailingRefreshScheduled: Boolean = false,
    val sensitiveSequenceActive: Boolean = false,
    val sensitiveHomeSentElapsed: Long = 0L,
    val sensitiveAttempts: Int = 0,
    val boundaryScheduledAt: Long? = null
)

sealed class GuardEvent {
    data class WindowChanged(
        val pkg: String,
        val cls: String?,
        val isOwnOverlay: Boolean,
        val visibleAppPackages: Set<String>,
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class WindowsUpdated(
        val visibleAppPackages: Set<String>,
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class ScreenOff(val nowElapsed: Long) : GuardEvent()

    data class ScreenOn(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class UserPresent(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class Refresh(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState,
        val visibleAppPackages: Set<String>? = null,
        val afterWake: Boolean = false
    ) : GuardEvent()

    data class CallModeChanged(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class LockRetryTick(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class TrailingRefreshTick(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class SensitiveLockTick(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class CallCheckTick(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()

    data class VisibleBoundaryTick(
        val nowElapsed: Long,
        val nowWall: Long,
        val device: GuardDeviceState
    ) : GuardEvent()
}

sealed class GuardEffect {
    data class ShowOverlay(val until: Instant?) : GuardEffect()
    data object RemoveOverlay : GuardEffect()
    data object GoHome : GuardEffect()
    data object LockScreen : GuardEffect()
    data class ScheduleTimer(val id: GuardTimerId, val delayMs: Long) : GuardEffect()
    data class CancelTimer(val id: GuardTimerId) : GuardEffect()
    data class RecordLockLatency(val latencyMs: Long) : GuardEffect()
    data class RecordSensitiveHomeLatency(val latencyMs: Long) : GuardEffect()
    data object RefreshExemptionsIfNeeded : GuardEffect()
    data object TriggerBoundaryReconcile : GuardEffect()
    data class LogInfo(val message: String) : GuardEffect()
    data class LogDebug(val message: String) : GuardEffect()
    data class LogWarn(val message: String) : GuardEffect()
}

data class GuardDecision(
    val pkg: String?,
    val sensitive: Boolean,
    val exempt: Boolean,
    val display: FocusDisplay
)

/**
 * Pure, side-effect-free state machine for [FocusAccessibilityService].
 *
 * All enforcement decisions, sensitive-first rules, multi-window checks, cover-first overlays,
 * event-driven HOME->launcher->LOCK transitions, and lock retry loops live here so they can be
 * exhaustively unit-tested and log-replayed on the JVM without Android/Robolectric.
 */
object FocusGuardStateMachine {
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    val SYSTEM_CHROME_PACKAGES = setOf(SYSTEM_UI_PACKAGE, "android")

    const val FRESH_WAKE_EVENT_MS = 300L
    const val LOCK_MIN_GAP_MS = 250L
    const val MAX_LOCK_RETRIES = 3
    const val BOUNDARY_GRACE_MS = 250L
    const val MIN_BOUNDARY_DELAY_MS = 250L
    const val CALL_CHECK_INTERVAL_MS = 2_000L

    fun resolveDecidingPackage(state: GuardState, strictSession: Boolean, afterWake: Boolean): String? {
        val fg = state.foregroundPackage
        if (fg != null && fg !in SYSTEM_CHROME_PACKAGES) return fg
        if ((afterWake || state.wakeRelockPending) && state.lastRealAppPackage != null) {
            return state.lastRealAppPackage
        }
        return state.lastRealAppPackage ?: if (strictSession) null else fg
    }

    fun isExemptWindow(
        decidingPackage: String?,
        strictSession: Boolean,
        exemptions: Set<String>,
        selfPackage: String
    ): Boolean {
        if (decidingPackage == selfPackage) return true
        return if (strictSession) {
            decidingPackage != null &&
                decidingPackage !in SYSTEM_CHROME_PACKAGES &&
                decidingPackage in exemptions
        } else {
            decidingPackage == null || decidingPackage in exemptions
        }
    }

    private fun isAllowedSelfDialogPackage(pkg: String?, ctx: GuardPolicyContext): Boolean =
        ctx.selfSystemDialogActive && pkg != null && pkg in ctx.permissionControllerPackages

    /**
     * Single decision source for both foreground window events and multi-window (floating/split/PiP)
     * visible app inspection.
     *
     * INVARIANT: Sensitive packages are ALWAYS evaluated first and can NEVER be overridden by exemptions,
     * with the single narrow exception of a runtime permission / RoleManager dialog explicitly launched
     * by Hyper Focus itself ([GuardPolicyContext.selfSystemDialogActive]).
     */
    fun decide(state: GuardState, ctx: GuardPolicyContext, afterWake: Boolean): GuardDecision {
        val snapshot = ctx.snapshot
        val strict = snapshot.strictPhoneLockActive
        val decidingPkg = resolveDecidingPackage(state, strict, afterWake)

        // 1. Sensitive check comes FIRST (foreground deciding package OR any visible floating/split window),
        //    except for an active self-initiated permission/role consent dialog.
        if (!isAllowedSelfDialogPackage(decidingPkg, ctx) &&
            snapshot.isSensitivePackage(decidingPkg, ctx.extraSensitivePackages)
        ) {
            return GuardDecision(decidingPkg, sensitive = true, exempt = false, display = FocusDisplay.GO_HOME)
        }
        val visibleSensitive = state.visibleAppPackages.firstOrNull {
            !isAllowedSelfDialogPackage(it, ctx) && snapshot.isSensitivePackage(it, ctx.extraSensitivePackages)
        }
        if (visibleSensitive != null) {
            return GuardDecision(visibleSensitive, sensitive = true, exempt = false, display = FocusDisplay.GO_HOME)
        }

        // 2. Check foreground package exemption & display.
        val exempt = isAllowedSelfDialogPackage(decidingPkg, ctx) ||
            isExemptWindow(decidingPkg, strict, ctx.exemptions, ctx.selfPackage)
        val primaryDisplay = if (isAllowedSelfDialogPackage(decidingPkg, ctx)) {
            FocusDisplay.NORMAL
        } else {
            snapshot.display(decidingPkg, exempt, ctx.extraSensitivePackages)
        }

        // 3. Check additional visible windows (floating window / split screen / PiP) so a blocked or
        //    non-exempt app cannot hide behind an exempt foreground app or launcher.
        if (state.visibleAppPackages.isNotEmpty() && primaryDisplay != FocusDisplay.LOCK_SCREEN) {
            for (visPkg in state.visibleAppPackages) {
                if (isAllowedSelfDialogPackage(visPkg, ctx)) continue
                val visExempt = isExemptWindow(visPkg, strict, ctx.exemptions, ctx.selfPackage)
                val visDisplay = snapshot.display(visPkg, visExempt, ctx.extraSensitivePackages)
                if (visDisplay == FocusDisplay.LOCK_SCREEN) {
                    return GuardDecision(visPkg, sensitive = false, exempt = false, display = FocusDisplay.LOCK_SCREEN)
                }
                if (visDisplay == FocusDisplay.OVERLAY && primaryDisplay == FocusDisplay.NORMAL) {
                    return GuardDecision(visPkg, sensitive = false, exempt = false, display = FocusDisplay.OVERLAY)
                }
            }
        }
        return GuardDecision(decidingPkg, sensitive = false, exempt = exempt, display = primaryDisplay)
    }

    fun reduce(
        state: GuardState,
        event: GuardEvent,
        ctx: GuardPolicyContext
    ): Pair<GuardState, List<GuardEffect>> {
        val effects = ArrayList<GuardEffect>()
        return when (event) {
            is GuardEvent.ScreenOff -> handleScreenOff(state, event, effects)
            is GuardEvent.ScreenOn -> {
                effects += GuardEffect.LogDebug(
                    "ACTION_SCREEN_ON: fg=${state.foregroundPackage} lastReal=${state.lastRealAppPackage}"
                )
                evaluateRefresh(state, event.nowElapsed, event.nowWall, event.device, afterWake = true, ctx, effects)
            }
            is GuardEvent.UserPresent -> {
                val anchored = if (state.wakeAnchorElapsed == 0L) {
                    state.copy(
                        wakeAnchorElapsed = event.nowElapsed,
                        wakeTriggerSource = "USER_PRESENT",
                        wakeRelockPending = true
                    )
                } else {
                    state.copy(wakeRelockPending = true)
                }
                val lastRealAge = if (anchored.lastRealAppEventElapsed > 0L) {
                    event.nowElapsed - anchored.lastRealAppEventElapsed
                } else -1L
                effects += GuardEffect.LogInfo(
                    "ACTION_USER_PRESENT: fg=${anchored.foregroundPackage} lastReal=${anchored.lastRealAppPackage} " +
                        "trigger=${anchored.wakeTriggerSource} lastRealAgeMs=$lastRealAge"
                )
                evaluateRefresh(anchored, event.nowElapsed, event.nowWall, event.device, afterWake = true, ctx, effects)
            }
            is GuardEvent.WindowChanged -> handleWindowChanged(state, event, ctx, effects)
            is GuardEvent.WindowsUpdated -> {
                val next = state.copy(visibleAppPackages = event.visibleAppPackages)
                evaluateRefresh(
                    next, event.nowElapsed, event.nowWall, event.device,
                    afterWake = next.wakeRelockPending, ctx, effects
                )
            }
            is GuardEvent.Refresh -> {
                val next = if (event.visibleAppPackages != null) {
                    state.copy(visibleAppPackages = event.visibleAppPackages)
                } else state
                evaluateRefresh(next, event.nowElapsed, event.nowWall, event.device, event.afterWake, ctx, effects)
            }
            is GuardEvent.CallModeChanged -> {
                evaluateRefresh(
                    state, event.nowElapsed, event.nowWall, event.device,
                    afterWake = state.wakeRelockPending, ctx, effects
                )
            }
            is GuardEvent.CallCheckTick -> {
                evaluateRefresh(
                    state, event.nowElapsed, event.nowWall, event.device,
                    afterWake = false, ctx, effects
                )
            }
            is GuardEvent.TrailingRefreshTick -> {
                val cleared = state.copy(trailingRefreshScheduled = false)
                effects += GuardEffect.LogDebug("trailingRefreshTick evaluating coalesced refresh")
                evaluateRefresh(
                    cleared, event.nowElapsed, event.nowWall, event.device,
                    afterWake = cleared.wakeRelockPending, ctx, effects
                )
            }
            is GuardEvent.VisibleBoundaryTick -> {
                val cleared = state.copy(boundaryScheduledAt = null)
                effects += GuardEffect.LogInfo("visible-boundary tick fired")
                effects += GuardEffect.TriggerBoundaryReconcile
                evaluateRefresh(
                    cleared, event.nowElapsed, event.nowWall, event.device,
                    afterWake = false, ctx, effects
                )
            }
            is GuardEvent.LockRetryTick -> handleLockRetryTick(state, event, ctx, effects)
            is GuardEvent.SensitiveLockTick -> handleSensitiveLockTick(state, event, ctx, effects)
        }
    }

    private fun sinceWakeMs(state: GuardState, now: Long): Long =
        if (state.wakeAnchorElapsed > 0L) (now - state.wakeAnchorElapsed).coerceAtLeast(0L) else -1L

    private fun handleScreenOff(
        state: GuardState,
        event: GuardEvent.ScreenOff,
        effects: MutableList<GuardEffect>
    ): Pair<GuardState, List<GuardEffect>> {
        if (state.lastLockAttemptElapsed > 0L) {
            val lockLatency = event.nowElapsed - state.lastLockAttemptElapsed
            if (lockLatency in 1L..5_000L) {
                effects += GuardEffect.RecordLockLatency(lockLatency)
            }
        }
        effects += GuardEffect.LogInfo(
            "ACTION_SCREEN_OFF: fg=${state.foregroundPackage} lastReal=${state.lastRealAppPackage} " +
                "trigger=${state.wakeTriggerSource} relockLatencyMs=${sinceWakeMs(state, event.nowElapsed)}"
        )
        effects += GuardEffect.CancelTimer(GuardTimerId.LOCK_RETRY)
        effects += GuardEffect.CancelTimer(GuardTimerId.TRAILING_REFRESH)
        effects += GuardEffect.CancelTimer(GuardTimerId.SENSITIVE_LOCK)
        effects += GuardEffect.CancelTimer(GuardTimerId.CALL_CHECK)
        effects += GuardEffect.CancelTimer(GuardTimerId.VISIBLE_BOUNDARY)
        if (state.overlayVisible) effects += GuardEffect.RemoveOverlay

        // Preserve foregroundPackage and lastRealAppPackage across screen-off; arm wakeRelockPending.
        val next = state.copy(
            visibleAppPackages = emptySet(),
            wakeRelockPending = true,
            wakeAnchorElapsed = 0L,
            wakeTriggerSource = "none",
            overlayVisible = false,
            lockRetryCount = 0,
            lockRetryScheduled = false,
            trailingRefreshScheduled = false,
            sensitiveSequenceActive = false,
            sensitiveHomeSentElapsed = 0L,
            sensitiveAttempts = 0,
            boundaryScheduledAt = null
        )
        return next to effects
    }

    private fun handleWindowChanged(
        state: GuardState,
        event: GuardEvent.WindowChanged,
        ctx: GuardPolicyContext,
        effects: MutableList<GuardEffect>
    ): Pair<GuardState, List<GuardEffect>> {
        if (event.isOwnOverlay) return state to effects

        var next = state.copy(
            foregroundPackage = event.pkg,
            visibleAppPackages = event.visibleAppPackages
        )
        if (event.pkg !in SYSTEM_CHROME_PACKAGES) {
            next = next.copy(
                lastRealAppPackage = event.pkg,
                lastRealAppEventElapsed = event.nowElapsed
            )
        }

        // Event-driven HOME -> launcher -> LOCK acceleration:
        // If we just dispatched HOME for a sensitive package and a non-sensitive real app (launcher)
        // just came forward, lock immediately instead of waiting for the full fallback timer.
        if (next.sensitiveSequenceActive &&
            next.sensitiveAttempts == 0 &&
            event.pkg !in SYSTEM_CHROME_PACKAGES &&
            !ctx.snapshot.isSensitivePackage(event.pkg, ctx.extraSensitivePackages) &&
            event.visibleAppPackages.none { ctx.snapshot.isSensitivePackage(it, ctx.extraSensitivePackages) } &&
            ctx.snapshot.sensitiveProtectionActive &&
            event.device.interactive &&
            !event.device.keyguardLocked &&
            !event.device.callActive
        ) {
            val homeLatency = event.nowElapsed - next.sensitiveHomeSentElapsed
            if (homeLatency in 1L..5_000L) {
                effects += GuardEffect.RecordSensitiveHomeLatency(homeLatency)
            }
            effects += GuardEffect.CancelTimer(GuardTimerId.SENSITIVE_LOCK)
            effects += GuardEffect.LockScreen
            effects += GuardEffect.ScheduleTimer(GuardTimerId.SENSITIVE_LOCK, ctx.adaptiveLockRetryMs)
            effects += GuardEffect.LogInfo(
                "sensitiveLock event-driven after launcher (${event.pkg}) in ${homeLatency}ms"
            )
            next = next.copy(
                sensitiveAttempts = 1,
                lastLockAttemptElapsed = event.nowElapsed
            )
            return next to effects
        }

        // Second wake-relock trigger: if keyguard is already open while wakeRelockPending is armed,
        // do not wait for ACTION_USER_PRESENT to arrive.
        val keyguardOpen = !event.device.keyguardLocked
        var triggerAfterWake = false
        if (next.wakeRelockPending && keyguardOpen) {
            if (next.wakeAnchorElapsed == 0L) {
                next = next.copy(
                    wakeAnchorElapsed = event.nowElapsed,
                    wakeTriggerSource = "WINDOW_OPEN"
                )
                effects += GuardEffect.LogInfo(
                    "wake-window-trigger: pkg=${event.pkg} cls=${event.cls} lastReal=${next.lastRealAppPackage}"
                )
            }
            triggerAfterWake = true
            if (event.pkg !in SYSTEM_CHROME_PACKAGES &&
                event.nowElapsed - next.wakeAnchorElapsed > FRESH_WAKE_EVENT_MS
            ) {
                next = next.copy(wakeRelockPending = false)
            }
        }

        effects += GuardEffect.LogDebug(
            "windowEvent: pkg=${event.pkg} cls=${event.cls} lastReal=${next.lastRealAppPackage} " +
                "visible=${next.visibleAppPackages.size} keyguardOpen=$keyguardOpen wakePending=${next.wakeRelockPending}"
        )
        return evaluateRefresh(
            next, event.nowElapsed, event.nowWall, event.device,
            afterWake = triggerAfterWake || next.wakeRelockPending, ctx, effects
        )
    }

    private fun evaluateRefresh(
        state: GuardState,
        nowElapsed: Long,
        nowWall: Long,
        device: GuardDeviceState,
        afterWake: Boolean,
        ctx: GuardPolicyContext,
        effects: MutableList<GuardEffect>
    ): Pair<GuardState, List<GuardEffect>> {
        var next = state
        val snapshot = ctx.snapshot
        val d = decide(next, ctx, afterWake)
        val selectedBlocked = d.pkg != null && d.pkg in snapshot.blockedPackages

        // Schedule or clear visible boundary timer.
        val desiredBoundary = if (device.interactive) snapshot.nextBoundary?.toEpochMilli() else null
        if (desiredBoundary != next.boundaryScheduledAt) {
            effects += GuardEffect.CancelTimer(GuardTimerId.VISIBLE_BOUNDARY)
            if (desiredBoundary != null) {
                val delay = (desiredBoundary - nowWall + BOUNDARY_GRACE_MS).coerceAtLeast(MIN_BOUNDARY_DELAY_MS)
                effects += GuardEffect.ScheduleTimer(GuardTimerId.VISIBLE_BOUNDARY, delay)
            }
            next = next.copy(boundaryScheduledAt = desiredBoundary)
        }

        // Safety-net call check (API 31+ also fires instantly via OnModeChangedListener).
        effects += GuardEffect.CancelTimer(GuardTimerId.CALL_CHECK)
        if (device.interactive && !device.keyguardLocked && device.callActive &&
            (snapshot.phoneLockActive || selectedBlocked || d.sensitive)
        ) {
            effects += GuardEffect.ScheduleTimer(GuardTimerId.CALL_CHECK, CALL_CHECK_INTERVAL_MS)
        }

        if (device.keyguardLocked || !device.interactive || device.callActive) {
            next = cancelLockRetries(next, effects)
            next = cancelSensitiveSequence(next, effects)
            if (next.overlayVisible) {
                effects += GuardEffect.RemoveOverlay
                next = next.copy(overlayVisible = false)
            }
            return next to effects
        }

        effects += GuardEffect.RefreshExemptionsIfNeeded
        effects += GuardEffect.LogDebug(
            "refresh: display=${d.display} session=${snapshot.phoneLockActive} " +
                "strict=${snapshot.strictPhoneLockActive} selectedBlocked=$selectedBlocked " +
                "sensitive=${d.sensitive} sensitiveProtection=${snapshot.sensitiveProtectionActive} " +
                "exempt=${d.exempt} deciding=${d.pkg} fg=${next.foregroundPackage} " +
                "lastReal=${next.lastRealAppPackage} afterWake=$afterWake wakePending=${next.wakeRelockPending}"
        )

        when (d.display) {
            FocusDisplay.NORMAL -> {
                next = cancelLockRetries(next.copy(wakeRelockPending = false), effects)
                // Keep cover while HOME->LOCK is in flight so Settings never flashes.
                if (!next.sensitiveSequenceActive && next.overlayVisible) {
                    effects += GuardEffect.RemoveOverlay
                    next = next.copy(overlayVisible = false)
                }
            }
            FocusDisplay.OVERLAY -> {
                next = cancelLockRetries(next.copy(wakeRelockPending = false), effects)
                effects += GuardEffect.ShowOverlay(snapshot.release(d.pkg))
                next = next.copy(overlayVisible = true)
            }
            FocusDisplay.GO_HOME -> {
                effects += GuardEffect.ShowOverlay(snapshot.release(d.pkg))
                next = cancelLockRetries(next.copy(overlayVisible = true), effects)
                if (!next.sensitiveSequenceActive) {
                    effects += GuardEffect.GoHome
                    effects += GuardEffect.LogInfo("sensitive GO_HOME dispatched: pkg=${d.pkg}")
                    effects += GuardEffect.ScheduleTimer(GuardTimerId.SENSITIVE_LOCK, ctx.adaptiveHomeToLockMs)
                    // Clear stale sensitive package so a late launcher event cannot re-decide on Settings.
                    next = next.copy(
                        foregroundPackage = if (next.foregroundPackage == d.pkg) null else next.foregroundPackage,
                        lastRealAppPackage = if (next.lastRealAppPackage == d.pkg) null else next.lastRealAppPackage,
                        visibleAppPackages = if (d.pkg != null) next.visibleAppPackages - d.pkg else next.visibleAppPackages,
                        sensitiveSequenceActive = true,
                        sensitiveHomeSentElapsed = nowElapsed,
                        sensitiveAttempts = 0
                    )
                }
            }
            FocusDisplay.LOCK_SCREEN -> {
                effects += GuardEffect.ShowOverlay(snapshot.release(d.pkg))
                next = next.copy(overlayVisible = true)
                val elapsedSinceLast = nowElapsed - next.lastLockAttemptElapsed
                if (elapsedSinceLast >= LOCK_MIN_GAP_MS) {
                    effects += GuardEffect.CancelTimer(GuardTimerId.LOCK_RETRY)
                    effects += GuardEffect.CancelTimer(GuardTimerId.TRAILING_REFRESH)
                    effects += GuardEffect.LockScreen
                    effects += GuardEffect.LogInfo(
                        "LOCK_SCREEN dispatched: deciding=${d.pkg} trigger=${next.wakeTriggerSource} " +
                            "afterWake=$afterWake sinceWakeMs=${sinceWakeMs(next, nowElapsed)}"
                    )
                    effects += GuardEffect.ScheduleTimer(GuardTimerId.LOCK_RETRY, ctx.adaptiveLockRetryMs)
                    next = next.copy(
                        lastLockAttemptElapsed = nowElapsed,
                        lockRetryCount = 0,
                        lockRetryScheduled = true,
                        trailingRefreshScheduled = false
                    )
                } else if (!next.lockRetryScheduled && !next.trailingRefreshScheduled) {
                    val remaining = (LOCK_MIN_GAP_MS - elapsedSinceLast).coerceAtLeast(25L)
                    effects += GuardEffect.ScheduleTimer(GuardTimerId.TRAILING_REFRESH, remaining)
                    next = next.copy(trailingRefreshScheduled = true)
                }
            }
        }
        return next to effects
    }

    private fun handleLockRetryTick(
        state: GuardState,
        event: GuardEvent.LockRetryTick,
        ctx: GuardPolicyContext,
        effects: MutableList<GuardEffect>
    ): Pair<GuardState, List<GuardEffect>> {
        var next = state.copy(lockRetryScheduled = false)
        if (event.device.keyguardLocked || !event.device.interactive || event.device.callActive) {
            effects += GuardEffect.LogDebug(
                "lockRetry stopped: locked=${event.device.keyguardLocked} " +
                    "interactive=${event.device.interactive} callActive=${event.device.callActive}"
            )
            return cancelLockRetries(next, effects) to effects
        }
        val d = decide(next, ctx, afterWake = next.wakeRelockPending)
        if (d.display != FocusDisplay.LOCK_SCREEN) {
            effects += GuardEffect.LogDebug("lockRetry stopped: display=${d.display} deciding=${d.pkg}")
            next = cancelLockRetries(next, effects)
            return evaluateRefresh(next, event.nowElapsed, event.nowWall, event.device, afterWake = false, ctx, effects)
        }
        if (next.lockRetryCount >= MAX_LOCK_RETRIES) {
            effects += GuardEffect.LogWarn("lockRetry exhausted ($MAX_LOCK_RETRIES); keeping cover-first overlay active")
            effects += GuardEffect.ShowOverlay(ctx.snapshot.release(d.pkg))
            return next.copy(overlayVisible = true) to effects
        }
        val attempt = next.lockRetryCount + 1
        effects += GuardEffect.ShowOverlay(ctx.snapshot.release(d.pkg))
        effects += GuardEffect.LockScreen
        effects += GuardEffect.LogInfo(
            "lockRetry #$attempt: deciding=${d.pkg} fg=${next.foregroundPackage} " +
                "lastReal=${next.lastRealAppPackage} trigger=${next.wakeTriggerSource} " +
                "sinceWakeMs=${sinceWakeMs(next, event.nowElapsed)}"
        )
        val scheduleMore = attempt < MAX_LOCK_RETRIES
        if (scheduleMore) {
            effects += GuardEffect.ScheduleTimer(GuardTimerId.LOCK_RETRY, ctx.adaptiveLockRetryMs)
        }
        return next.copy(
            lockRetryCount = attempt,
            lastLockAttemptElapsed = event.nowElapsed,
            overlayVisible = true,
            lockRetryScheduled = scheduleMore
        ) to effects
    }

    private fun handleSensitiveLockTick(
        state: GuardState,
        event: GuardEvent.SensitiveLockTick,
        ctx: GuardPolicyContext,
        effects: MutableList<GuardEffect>
    ): Pair<GuardState, List<GuardEffect>> {
        if (event.device.keyguardLocked || !event.device.interactive || event.device.callActive) {
            effects += GuardEffect.LogDebug(
                "sensitiveLock done/stopped: locked=${event.device.keyguardLocked} interactive=${event.device.interactive}"
            )
            return state.copy(sensitiveSequenceActive = false, sensitiveAttempts = 0) to effects
        }
        if (!ctx.snapshot.sensitiveProtectionActive) {
            val cleared = state.copy(sensitiveSequenceActive = false, sensitiveAttempts = 0)
            return evaluateRefresh(cleared, event.nowElapsed, event.nowWall, event.device, afterWake = false, ctx, effects)
        }
        if (state.sensitiveAttempts >= MAX_LOCK_RETRIES) {
            effects += GuardEffect.LogWarn("sensitiveLock exhausted ($MAX_LOCK_RETRIES)")
            val cleared = state.copy(sensitiveSequenceActive = false, sensitiveAttempts = 0)
            // Re-evaluate so overlay is removed if we are already safely on the home screen.
            return evaluateRefresh(cleared, event.nowElapsed, event.nowWall, event.device, afterWake = false, ctx, effects)
        }
        val attempt = state.sensitiveAttempts + 1
        effects += GuardEffect.LockScreen
        effects += GuardEffect.LogInfo("sensitiveLock #$attempt: fg=${state.foregroundPackage}")
        effects += GuardEffect.ScheduleTimer(GuardTimerId.SENSITIVE_LOCK, ctx.adaptiveLockRetryMs)
        return state.copy(
            sensitiveSequenceActive = true,
            sensitiveAttempts = attempt,
            lastLockAttemptElapsed = event.nowElapsed
        ) to effects
    }

    private fun cancelLockRetries(state: GuardState, effects: MutableList<GuardEffect>): GuardState {
        if (state.lockRetryScheduled) effects += GuardEffect.CancelTimer(GuardTimerId.LOCK_RETRY)
        if (state.trailingRefreshScheduled) effects += GuardEffect.CancelTimer(GuardTimerId.TRAILING_REFRESH)
        return state.copy(
            lockRetryCount = 0,
            lockRetryScheduled = false,
            trailingRefreshScheduled = false
        )
    }

    private fun cancelSensitiveSequence(state: GuardState, effects: MutableList<GuardEffect>): GuardState {
        if (state.sensitiveSequenceActive) effects += GuardEffect.CancelTimer(GuardTimerId.SENSITIVE_LOCK)
        return state.copy(
            sensitiveSequenceActive = false,
            sensitiveHomeSentElapsed = 0L,
            sensitiveAttempts = 0
        )
    }
}
