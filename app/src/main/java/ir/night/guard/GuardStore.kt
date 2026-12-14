// Sonnet 5.5 — Hyper Focus 0.3.7 batch 2 (coordinator + store + quiet mode), 2026-12-14 ~16:01 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See PolicyCoordinator-037-batch2.kt in this directory for the full batch-2 notes.
// This file: GuardStore.kt — per Sonnet, ONLY delayClock() and its overload were
// added vs 0.3.6; the rest is unchanged (verify with diff — see below).
// FEREYDOUN'S VERIFICATION: diff against the 0.3.6 file confirms only the two
// delayClock functions were added (no other lines changed). delayClock() reads
// clockSuspect(wall, persistCheckpoint = false) — no disk write unless a new
// tamper event is detected. The overload takes an existing wall reading and
// suspect verdict so callers stay consistent.
package ir.night.guard

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.time.Instant

class GuardStore(context: Context) {
    private val de = context.applicationContext.createDeviceProtectedStorageContext()
    private val prefs: SharedPreferences = de.getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)

    val repository by lazy { PlanRepository(prefs) }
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

    val lastErrorSummary: String?
        get() = prefs.getString(KEY_LAST_ERROR, null)

    val lastHeartbeatMillis: Long
        get() = prefs.getLong(KEY_LAST_HEARTBEAT_MS, 0L)

    private val bootCount by lazy { Settings.Global.getInt(de.contentResolver, Settings.Global.BOOT_COUNT, -1) }

    /**
     * One reading of every clock the delay logic needs. persistCheckpoint = false: no disk write
     * unless a brand-new tamper event is detected.
     */
    fun delayClock(): DelayClock {
        val wall = System.currentTimeMillis()
        return delayClock(wall, clockSuspect(wall, persistCheckpoint = false))
    }

    /** For callers that already hold a wall reading and a suspect verdict, so all clocks stay consistent. */
    fun delayClock(wallMs: Long, suspect: Boolean) =
        DelayClock(wallMs, SystemClock.elapsedRealtime(), bootCount, suspect)

    /** Persist uncaught Throwable diagnostics without ever crashing the caller. */
    @Synchronized
    fun recordError(source: String, throwable: Throwable) {
        val summary = "${System.currentTimeMillis()}|$source|${throwable.javaClass.simpleName}: ${throwable.message.orEmpty()}"
            .take(320)
        runCatching {
            prefs.edit()
                .putString(KEY_LAST_ERROR, summary)
                .putLong(KEY_LAST_ERROR_MS, System.currentTimeMillis())
                .apply()
        }
    }

    /** Persist heartbeat timestamp for post-mortem death triage. */
    @Synchronized
    fun recordHeartbeat(nowMillis: Long = System.currentTimeMillis(), focusAlive: Boolean) {
        runCatching {
            prefs.edit()
                .putLong(KEY_LAST_HEARTBEAT_MS, nowMillis)
                .putBoolean(KEY_LAST_HEARTBEAT_FOCUS_ALIVE, focusAlive)
                .apply()
        }
    }

    @Synchronized
    fun resolveTimerRemaining(nowMillis: Long, persist: Boolean = false): Long {
        val end = prefs.getLong(KEY_TIMER_END, 0L) * 1000
        if (end == 0L) return 0
        val elapsed = SystemClock.elapsedRealtime()
        val timer = OneShotTimer(end, prefs.getLong(KEY_TIMER_ELAPSED_END, 0),
            prefs.getLong("timer_checkpoint", 0), prefs.getInt(KEY_TIMER_BOOT, -2),
            prefs.getLong(KEY_TIMER_REMAINING_MS, -1), prefs.getLong(KEY_TIMER_DURATION, 7200L) * 1000)
        val lastWall = prefs.getLong(KEY_LAST_WALL, 0)
        val jump = lastWall > 0 && nowMillis - lastWall > timer.savedRemaining + CLOCK_TOLERANCE_MS &&
            elapsed < timer.savedRemaining
        val remaining = timer.remaining(nowMillis, elapsed, bootCount, prefs.getBoolean(KEY_CLOCK_SUSPECT, false) || jump)
        if (persist) {
            if (remaining == 0L) clearExpiredTimer()
            else if (!timer.sameBoot(bootCount, elapsed) || timer.savedRemaining - remaining >= 15000 ||
                kotlin.math.abs(nowMillis + remaining - end) > 1000) {
                commitEdit {
                    putInt(KEY_TIMER_BOOT, bootCount)
                    putLong("timer_checkpoint", elapsed)
                    putLong(KEY_TIMER_ELAPSED_END, elapsed + remaining)
                    putLong(KEY_TIMER_REMAINING_MS, remaining)
                    putLong(KEY_TIMER_END, (nowMillis + remaining + 999) / 1000)
                }
            }
        }
        return remaining
    }

    var themeMode: String
        get() = prefs.getString(KEY_THEME_MODE, THEME_DARK) ?: THEME_DARK
        set(value) = commitEdit { putString(KEY_THEME_MODE, value) }

    /**
     * C1: Detect gross clock rollback OR forward jump on the same boot (and cross-boot rollback),
     * ignoring small NTP adjustments.
     * UI snapshot reads pass persistCheckpoint=false to avoid main-thread disk fsyncs unless
     * a brand-new tamper event is detected.
     */
    @Synchronized
    fun clockSuspect(
        nowMillis: Long = System.currentTimeMillis(),
        persistCheckpoint: Boolean = true
    ): Boolean {
        val elapsed = SystemClock.elapsedRealtime()
        val lastWall = prefs.getLong(KEY_LAST_WALL, 0L)
        val lastElapsed = prefs.getLong(KEY_LAST_ELAPSED, 0L)
        val checkpointBoot = prefs.getInt(KEY_CLOCK_BOOT, -1)
        val sameBootLikely = elapsed >= lastElapsed &&
            (bootCount < 0 || checkpointBoot < 0 || checkpointBoot == bootCount)

        val expectedWall = lastWall + (elapsed - lastElapsed)
        val sameBootRollback = lastWall != 0L && sameBootLikely &&
            nowMillis + CLOCK_TOLERANCE_MS < expectedWall
        val sameBootForwardJump = lastWall != 0L && sameBootLikely &&
            nowMillis - CLOCK_TOLERANCE_MS > expectedWall
        val crossBootRollback = lastWall != 0L && !sameBootLikely &&
            nowMillis + CLOCK_TOLERANCE_MS < lastWall

        val suspicious = sameBootRollback || sameBootForwardJump || crossBootRollback
        val existing = prefs.getBoolean(KEY_CLOCK_SUSPECT, false)
        val recovered = existing && !suspicious && sameBootLikely &&
            elapsed - prefs.getLong(KEY_CLOCK_SUSPECT_ELAPSED, 0) >= RECOVERY_STABLE_MS
        val result = suspicious || (existing && !recovered)

        if (suspicious && !existing) {
            Log.w(
                TAG,
                "Clock tamper detected: rollback=$sameBootRollback forward=$sameBootForwardJump " +
                    "crossBootRollback=$crossBootRollback now=$nowMillis expected=$expectedWall"
            )
        }

        val shouldPersist = suspicious || recovered || (existing && !sameBootLikely) ||
            (persistCheckpoint && (lastWall == 0L || !sameBootLikely || elapsed - lastElapsed >= CHECKPOINT_INTERVAL_MS))
        if (shouldPersist) {
            commitEdit {
                putLong(KEY_LAST_WALL, nowMillis)
                putLong(KEY_LAST_ELAPSED, elapsed)
                putInt(KEY_CLOCK_BOOT, bootCount)
                putBoolean(KEY_CLOCK_SUSPECT, result)
                if (suspicious || (existing && !sameBootLikely)) {
                    // Continue in-flight occurrences on the original timeline until they end.
                    val previous = if (sameBootLikely) expectedWall + scheduleOffset() else lastWall
                    val at = Instant.ofEpochMilli(previous)
                    val state = PlanEngine.evaluate(repository.plans, repository.settings, at)
                    val until = state.occurrences.filter { it.guardStart <= at }.maxOfOrNull { it.end }
                    val hold = (until?.toEpochMilli() ?: previous) - previous
                    putLong("offset", if (hold > 0) previous - nowMillis else 0)
                    putLong("hold_until", elapsed + hold)
                } else if (elapsed >= prefs.getLong("hold_until", 0)) remove("offset")
                if (suspicious || (existing && !sameBootLikely)) {
                    putLong(KEY_CLOCK_SUSPECT_ELAPSED, elapsed)
                    remove("clock_suspect_boot")
                }
            }
        }
        return result
    }

    fun scheduleOffset(): Long =
        if (SystemClock.elapsedRealtime() < prefs.getLong("hold_until", 0) &&
            prefs.getInt(KEY_CLOCK_BOOT, -2) == bootCount) prefs.getLong("offset", 0) else 0

    @Synchronized
    internal fun startTimer(nowSeconds: Long, durationSeconds: Long): Long {
        val end = Math.addExact(nowSeconds, durationSeconds)
        val durationMs = durationSeconds * 1000L
        commitEdit {
            putLong("timer_checkpoint", SystemClock.elapsedRealtime())
            putLong(KEY_TIMER_END, end)
            putLong(KEY_TIMER_DURATION, durationSeconds)
            putInt(KEY_TIMER_BOOT, bootCount)
            putLong(KEY_TIMER_ELAPSED_END, SystemClock.elapsedRealtime() + durationMs)
            putLong(KEY_TIMER_REMAINING_MS, durationMs)
        }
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
        private const val KEY_LAST_ERROR = "diag_last_error"
        private const val KEY_LAST_ERROR_MS = "diag_last_error_ms"
        private const val KEY_LAST_HEARTBEAT_MS = "diag_last_heartbeat_ms"
        private const val KEY_LAST_HEARTBEAT_FOCUS_ALIVE = "diag_last_heartbeat_focus_alive"
    }
}
