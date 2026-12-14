package ir.night.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

private const val TAG = "GuardPolicy"

object PolicyScheduler {
    const val ACTION = "ir.night.guard.POLICY_ALARM"
    private const val FALLBACK_DELAY_MS = 60_000L

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            GuardNotifier.RC_POLICY_ALARM,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(alarmIntent(context))
        Log.d(TAG, "Policy alarm cancelled")
    }

    /** Short fallback alarm armed when reconcile() fails before scheduling. Inexact by design. */
    fun scheduleFallback(context: Context, delayMs: Long = FALLBACK_DELAY_MS) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = System.currentTimeMillis() + delayMs
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, alarmIntent(context))
            Log.w(TAG, "Scheduled fallback policy alarm in ${delayMs / 1000L}s")
        }.onFailure { Log.e(TAG, "Failed to schedule fallback alarm", it) }
    }

    /**
     * Always re-arms with no in-memory cache (re-setting with an equal PendingIntent replaces the old one).
     * Prefers [AlarmManager.setExactAndAllowWhileIdle] so focus boundaries wake reliably through Doze
     * without hijacking the status-bar / lockscreen "Next Alarm" clock icon. Falls back to
     * [AlarmManager.setAndAllowWhileIdle] if exact-alarm permission is not granted.
     */
    @Suppress("UNUSED_PARAMETER")
    fun scheduleNext(context: Context, s: ProtectionSnapshot, forceReschedule: Boolean = false) {
        val next = s.nextBoundary?.toEpochMilli()
        if (next == null) {
            cancel(context)
            return
        }
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val nowMs = System.currentTimeMillis()
        val triggerMs = maxOf(next, nowMs + 1_000L)
        val pending = alarmIntent(context)
        val exactAllowed = Build.VERSION.SDK_INT < 31 || alarm.canScheduleExactAlarms()
        if (exactAllowed) {
            try {
                alarm.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
                Log.i(TAG, "Scheduled exact boundary at $triggerMs (in ${(triggerMs - nowMs) / 1000L}s)")
                return
            } catch (e: SecurityException) {
                Log.w(TAG, "setExactAndAllowWhileIdle refused; falling back to setAndAllowWhileIdle", e)
            }
        }
        alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
        Log.i(TAG, "Scheduled inexact boundary at $triggerMs (in ${(triggerMs - nowMs) / 1000L}s)")
    }
}
