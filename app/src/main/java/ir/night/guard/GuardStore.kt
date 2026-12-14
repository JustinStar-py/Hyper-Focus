package ir.night.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/**
 * Immutable in-memory snapshot of clock tamper state and schedule hold offset.
 * Read lock-free on the accessibility/UI hot path; persisted only on policyExecutor or explicit sync calls.
 */
internal data class ClockState(
    val lastWall: Long,
    val lastElapsed: Long,
    val checkpointBoot: Int,
    val suspect: Boolean,
    val suspectElapsed: Long,
    val offset: Long,
    val holdUntil: Long
) {
    fun effectiveOffset(elapsed: Long, bootCount: Int): Long =
        if (elapsed < holdUntil && checkpointBoot == bootCount) offset else 0L
}

internal data class ClockVerdict(val suspect: Boolean, val offset: Long)

class GuardStore(
    context: Context,
    private val networkTimeDeltaMs: () -> Long? = defaultNetworkTimeDeltaMs
) {
    private val appContext = context.applicationContext
    private val de = appContext.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences = de.getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)
    private val storageDir: File = de.filesDir

    val repository by lazy { PlanRepository(prefs, storageDir) }
    val diagnostics by lazy { DiagnosticLog(File(storageDir, "diag_ring.json")) }

    private val bootCount by lazy {
        Settings.Global.getInt(de.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }

    private val clockRef = AtomicReference(loadInitialClockState())
    private val timerRef = AtomicReference(loadInitialTimer())

    private fun loadInitialClockState(): ClockState = ClockState(
        lastWall = prefs.getLong(KEY_LAST_WALL, 0L),
        lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, 0L),
        checkpointBoot = prefs.getInt(KEY_CLOCK_BOOT, -1),
        suspect = prefs.getBoolean(KEY_CLOCK_SUSPECT, false),
        suspectElapsed = prefs.getLong(KEY_CLOCK_SUSPECT_ELAPSED, 0L),
        offset = prefs.getLong("offset", 0L),
        holdUntil = prefs.getLong("hold_until", 0L)
    )

    private fun loadInitialTimer(): OneShotTimer? {
        val endSec = prefs.getLong(KEY_TIMER_END, 0L)
        if (endSec == 0L) return null
        return OneShotTimer(
            wallEnd = endSec * 1000L,
            elapsedEnd = prefs.getLong(KEY_TIMER_ELAPSED_END, 0L),
            checkpoint = prefs.getLong("timer_checkpoint", 0L),
            boot = prefs.getInt(KEY_TIMER_BOOT, -2),
            savedRemaining = prefs.getLong(KEY_TIMER_REMAINING_MS, -1L),
            duration = prefs.getLong(KEY_TIMER_DURATION, 7200L) * 1000L
        )
    }

    var reducedMotion: Boolean
        get() = prefs.getBoolean("reduce_motion", false)
        set(value) = commitEdit { putBoolean("reduce_motion", value) }

    val upgradeNotice get() = prefs.getBoolean("upgrade_notice", false)
    val needsIntro get() = !prefs.getBoolean("intro", false)
    fun acknowledgeIntro() = commitEdit {
        putBoolean("intro", true)
        remove("upgrade_notice")
    }

    fun cleanupAfterUnlock(context: Context) {
        if (!prefs.getBoolean("cleaned", false) && GuardRuntime.isUserUnlocked(context)) {
            if (context.getSharedPreferences("secret", Context.MODE_PRIVATE).edit().clear().commit())
                commitEdit { putBoolean("cleaned", true) }
        }
    }

    var messageRuleId: String?
        get() = prefs.getString("message_rule_id", null)
        set(value) = commitEdit { putString("message_rule_id", value) }

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_DARK) ?: THEME_DARK
        set(value) = commitEdit { putString(KEY_THEME_MODE, value) }

    var adaptiveHomeToLockMs: Long
        get() = prefs.getLong(KEY_ADAPTIVE_HOME_TO_LOCK_MS, AdaptiveTimingEstimator.DEFAULT_HOME_TO_LOCK_MS)
        set(value) = prefs.edit().putLong(KEY_ADAPTIVE_HOME_TO_LOCK_MS, value).apply()

    var adaptiveLockRetryMs: Long
        get() = prefs.getLong(KEY_ADAPTIVE_LOCK_RETRY_MS, AdaptiveTimingEstimator.DEFAULT_LOCK_RETRY_MS)
        set(value) = prefs.edit().putLong(KEY_ADAPTIVE_LOCK_RETRY_MS, value).apply()

    val lastErrorSummary: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)

    val lastHeartbeatMillis: Long
        get() = prefs.getLong(KEY_LAST_HEARTBEAT_MS, 0L)

    val currentTimerDurationMs: Long
        get() = timerRef.get()?.duration ?: 0L

    /**
     * One reading of every clock the delay logic needs. persistCheckpoint = false: zero locks and
     * zero main-thread disk writes.
     */
    fun delayClock(): DelayClock {
        val wall = System.currentTimeMillis()
        return delayClock(wall, evaluateClock(wall, persistCheckpoint = false).suspect)
    }

    /** For callers that already hold a wall reading and a suspect verdict, so all clocks stay consistent. */
    fun delayClock(wallMs: Long, suspect: Boolean) =
        DelayClock(wallMs, SystemClock.elapsedRealtime(), bootCount, suspect)

    /** Persist uncaught Throwable diagnostics without ever crashing the caller. */
    fun recordError(source: String, throwable: Throwable) {
        val detail = "${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}"
        val summary = "${System.currentTimeMillis()}|$source|$detail".take(320)
        runCatching {
            prefs.edit()
                .putString(KEY_LAST_ERROR, summary)
                .putLong(KEY_LAST_ERROR_MS, System.currentTimeMillis())
                .apply()
        }
        recordDiagnostic("E", source, detail)
    }

    /** Record an event into the persistent 50-entry diagnostic ring buffer asynchronously. */
    fun recordDiagnostic(level: String, source: String, message: String) {
        val wall = System.currentTimeMillis()
        val elapsed = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        runCatching {
            diagnostics.record(level, source, message, wallMs = wall, elapsedMs = elapsed, persist = false)
            GuardRuntime.policyExecutor.execute {
                runCatching { diagnostics.persistNow() }
            }
        }
    }

    /** Persist heartbeat timestamp for post-mortem death triage. */
    fun recordHeartbeat(nowMillis: Long = System.currentTimeMillis(), focusAlive: Boolean) {
        runCatching {
            prefs.edit()
                .putLong(KEY_LAST_HEARTBEAT_MS, nowMillis)
                .putBoolean(KEY_LAST_HEARTBEAT_FOCUS_ALIVE, focusAlive)
                .apply()
        }
    }

    /**
     * Lock-free on the hot path ([persist] == false): reads only [AtomicReference]s, zero disk I/O.
     * When [persist] == true (policyExecutor / tests), updates SharedPreferences checkpoint if needed.
     */
    fun resolveTimerRemaining(nowMillis: Long, persist: Boolean = false): Long {
        val timer = timerRef.get() ?: return 0L
        val elapsed = SystemClock.elapsedRealtime()
        val clock = clockRef.get()
        val lastWall = clock.lastWall
        val jump = lastWall > 0 && nowMillis - lastWall > timer.savedRemaining + CLOCK_TOLERANCE_MS &&
            elapsed < timer.savedRemaining
        val remaining = timer.remaining(nowMillis, elapsed, bootCount, clock.suspect || jump)
        if (persist) {
            synchronized(this) {
                val currentTimer = timerRef.get() ?: return remaining
                if (remaining == 0L) {
                    clearExpiredTimer()
                } else if (
                    !currentTimer.sameBoot(bootCount, elapsed) ||
                    currentTimer.savedRemaining - remaining >= 15_000L ||
                    abs(nowMillis + remaining - currentTimer.wallEnd) > 1_000L
                ) {
                    val newEndSec = (nowMillis + remaining + 999L) / 1000L
                    val updated = OneShotTimer(
                        wallEnd = newEndSec * 1000L,
                        elapsedEnd = elapsed + remaining,
                        checkpoint = elapsed,
                        boot = bootCount,
                        savedRemaining = remaining,
                        duration = currentTimer.duration
                    )
                    commitEdit {
                        putInt(KEY_TIMER_BOOT, bootCount)
                        putLong("timer_checkpoint", elapsed)
                        putLong(KEY_TIMER_ELAPSED_END, updated.elapsedEnd)
                        putLong(KEY_TIMER_REMAINING_MS, remaining)
                        putLong(KEY_TIMER_END, newEndSec)
                    }
                    timerRef.set(updated)
                }
            }
        }
        return remaining
    }

    /**
     * Lock-free clock tamper evaluation (same-boot rollback/forward jump, cross-boot rollback,
     * and Android 13+ local network-time clock drift).
     *
     * On the hot path ([persistCheckpoint] == false):
     * - Zero synchronized lock and zero main-thread disk writes.
     * - Updates in-memory [clockRef] immediately so tamper/recovery/offset take effect instantaneously,
     *   and schedules persistence asynchronously onto [GuardRuntime.policyExecutor].
     */
    internal fun evaluateClock(
        nowMillis: Long = System.currentTimeMillis(),
        persistCheckpoint: Boolean = true
    ): ClockVerdict {
        val elapsed = SystemClock.elapsedRealtime()
        val netDelta = runCatching { networkTimeDeltaMs() }.getOrNull()
        val networkDrift = netDelta != null && abs(netDelta) > CLOCK_TOLERANCE_MS

        var updatedState: ClockState
        var shouldPersist: Boolean
        var newlySuspect: Boolean
        var sameBootRollbackFlag = false
        var sameBootForwardFlag = false
        var crossBootRollbackFlag = false
        var expectedWallLogged = 0L

        while (true) {
            val prev = clockRef.get()
            val sameBootLikely = elapsed >= prev.lastElapsed &&
                (bootCount < 0 || prev.checkpointBoot < 0 || prev.checkpointBoot == bootCount)
            val expectedWall = prev.lastWall + (elapsed - prev.lastElapsed)
            val sameBootRollback = prev.lastWall != 0L && sameBootLikely &&
                nowMillis + CLOCK_TOLERANCE_MS < expectedWall
            val sameBootForwardJump = prev.lastWall != 0L && sameBootLikely &&
                nowMillis - CLOCK_TOLERANCE_MS > expectedWall
            val crossBootRollback = prev.lastWall != 0L && !sameBootLikely &&
                nowMillis + CLOCK_TOLERANCE_MS < prev.lastWall

            val suspicious = sameBootRollback || sameBootForwardJump || crossBootRollback || networkDrift
            val existing = prev.suspect
            val recovered = existing && !suspicious && sameBootLikely &&
                elapsed - prev.suspectElapsed >= RECOVERY_STABLE_MS
            val result = suspicious || (existing && !recovered)

            shouldPersist = suspicious || recovered || (existing && !sameBootLikely) ||
                (persistCheckpoint && (prev.lastWall == 0L || !sameBootLikely || elapsed - prev.lastElapsed >= CHECKPOINT_INTERVAL_MS))

            if (!shouldPersist) {
                return ClockVerdict(result, prev.effectiveOffset(elapsed, bootCount))
            }

            var nextOffset = prev.offset
            var nextHoldUntil = prev.holdUntil
            var nextSuspectElapsed = prev.suspectElapsed
            if (suspicious || (existing && !sameBootLikely)) {
                val previous = when {
                    prev.lastWall == 0L -> 0L
                    sameBootLikely -> expectedWall + prev.effectiveOffset(elapsed, bootCount)
                    else -> prev.lastWall
                }
                if (previous > 0L) {
                    val repoState = repository.currentState()
                    val at = Instant.ofEpochMilli(previous)
                    val eval = PlanEngine.evaluate(repoState.plans, repoState.settings, at)
                    val until = eval.occurrences.filter { it.guardStart <= at }.maxOfOrNull { it.end }
                    val hold = (until?.toEpochMilli() ?: previous) - previous
                    nextOffset = if (hold > 0L) previous - nowMillis else 0L
                    nextHoldUntil = elapsed + hold
                } else {
                    nextOffset = 0L
                    nextHoldUntil = elapsed
                }
                nextSuspectElapsed = elapsed
            } else if (elapsed >= prev.holdUntil) {
                nextOffset = 0L
            }

            updatedState = ClockState(
                lastWall = nowMillis,
                lastElapsed = elapsed,
                checkpointBoot = bootCount,
                suspect = result,
                suspectElapsed = nextSuspectElapsed,
                offset = nextOffset,
                holdUntil = nextHoldUntil
            )
            if (clockRef.compareAndSet(prev, updatedState)) {
                newlySuspect = suspicious && !existing
                sameBootRollbackFlag = sameBootRollback
                sameBootForwardFlag = sameBootForwardJump
                crossBootRollbackFlag = crossBootRollback
                expectedWallLogged = expectedWall
                break
            }
        }

        if (newlySuspect) {
            val msg = "rollback=$sameBootRollbackFlag forward=$sameBootForwardFlag " +
                "crossBootRollback=$crossBootRollbackFlag netDrift=$networkDrift " +
                "now=$nowMillis expected=$expectedWallLogged"
            Log.w(TAG, "Clock tamper detected: $msg")
            recordDiagnostic("W", "clock-tamper", msg)
        }

        if (persistCheckpoint) {
            persistClockStateSync(updatedState)
        } else {
            val toWrite = updatedState
            GuardRuntime.policyExecutor.execute {
                runCatching { persistClockStateSync(toWrite) }
                    .onFailure { Log.w(TAG, "Async clock state persist failed", it) }
            }
        }
        return ClockVerdict(updatedState.suspect, updatedState.effectiveOffset(elapsed, bootCount))
    }

    @Synchronized
    private fun persistClockStateSync(state: ClockState) {
        commitEdit {
            putLong(KEY_LAST_WALL, state.lastWall)
            putLong(KEY_LAST_ELAPSED, state.lastElapsed)
            putInt(KEY_CLOCK_BOOT, state.checkpointBoot)
            putBoolean(KEY_CLOCK_SUSPECT, state.suspect)
            putLong(KEY_CLOCK_SUSPECT_ELAPSED, state.suspectElapsed)
            if (state.offset != 0L) {
                putLong("offset", state.offset)
                putLong("hold_until", state.holdUntil)
            } else {
                remove("offset")
                putLong("hold_until", state.holdUntil)
            }
            remove("clock_suspect_boot")
        }
    }

    fun clockSuspect(
        nowMillis: Long = System.currentTimeMillis(),
        persistCheckpoint: Boolean = true
    ): Boolean = evaluateClock(nowMillis, persistCheckpoint).suspect

    fun scheduleOffset(): Long =
        clockRef.get().effectiveOffset(SystemClock.elapsedRealtime(), bootCount)

    @Synchronized
    internal fun startTimer(nowSeconds: Long, durationSeconds: Long): Long {
        val end = Math.addExact(nowSeconds, durationSeconds)
        val durationMs = durationSeconds * 1000L
        val elapsed = SystemClock.elapsedRealtime()
        val timer = OneShotTimer(
            wallEnd = end * 1000L,
            elapsedEnd = elapsed + durationMs,
            checkpoint = elapsed,
            boot = bootCount,
            savedRemaining = durationMs,
            duration = durationMs
        )
        commitEdit {
            putLong("timer_checkpoint", elapsed)
            putLong(KEY_TIMER_END, end)
            putLong(KEY_TIMER_DURATION, durationSeconds)
            putInt(KEY_TIMER_BOOT, bootCount)
            putLong(KEY_TIMER_ELAPSED_END, timer.elapsedEnd)
            putLong(KEY_TIMER_REMAINING_MS, durationMs)
        }
        timerRef.set(timer)
        return end
    }

    @Synchronized
    private fun clearExpiredTimer() {
        commitEdit {
            remove("timer_checkpoint")
            remove(KEY_TIMER_END)
            remove(KEY_TIMER_DURATION)
            remove(KEY_TIMER_BOOT)
            remove(KEY_TIMER_ELAPSED_END)
            remove(KEY_TIMER_REMAINING_MS)
        }
        timerRef.set(null)
    }

    private inline fun commitEdit(block: SharedPreferences.Editor.() -> Unit) {
        val editor = prefs.edit()
        editor.block()
        check(editor.commit()) { "Failed to persist guard policy metadata" }
    }

    companion object {
        private const val TAG = "GuardPolicy"
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"

        private const val CLOCK_TOLERANCE_MS = 5L * 60_000L
        private const val CHECKPOINT_INTERVAL_MS = 60_000L
        private const val RECOVERY_STABLE_MS = 60L * 60_000L
        // Reject uninitialized baseband / Robolectric 1970 epoch readings from currentNetworkTimeClock().
        private const val MIN_VALID_NETWORK_EPOCH_MS = 1_700_000_000_000L

        /**
         * Reads Android 13+'s local OS-cached network time clock (zero network I/O) and returns
         * `System.currentTimeMillis() - networkClock.millis()`. Returns null if unavailable, < API 33,
         * or if the returned epoch is uninitialized (< 2023).
         */
        val defaultNetworkTimeDeltaMs: () -> Long? = {
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    val netMs = SystemClock.currentNetworkTimeClock().millis()
                    if (netMs >= MIN_VALID_NETWORK_EPOCH_MS) System.currentTimeMillis() - netMs else null
                }.getOrNull()
            } else {
                null
            }
        }

        private const val KEY_LAST_WALL = "last_wall"
        private const val KEY_LAST_ELAPSED = "last_elapsed"
        private const val KEY_CLOCK_BOOT = "clock_checkpoint_boot"
        private const val KEY_CLOCK_SUSPECT = "clock_suspect"
        private const val KEY_CLOCK_SUSPECT_ELAPSED = "clock_suspect_elapsed"
        private const val KEY_TIMER_END = "test_lock_end_sec"
        private const val KEY_TIMER_DURATION = "session_duration_seconds"
        private const val KEY_TIMER_BOOT = "session_boot_count"
        private const val KEY_TIMER_ELAPSED_END = "session_end_elapsed_ms"
        private const val KEY_TIMER_REMAINING_MS = "session_remaining_ms"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_ADAPTIVE_HOME_TO_LOCK_MS = "adaptive_home_to_lock_ms"
        private const val KEY_ADAPTIVE_LOCK_RETRY_MS = "adaptive_lock_retry_ms"
        private const val KEY_LAST_ERROR = "diag_last_error"
        private const val KEY_LAST_ERROR_MS = "diag_last_error_ms"
        private const val KEY_LAST_HEARTBEAT_MS = "diag_last_heartbeat_ms"
        private const val KEY_LAST_HEARTBEAT_FOCUS_ALIVE = "diag_last_heartbeat_focus_alive"
    }
}
