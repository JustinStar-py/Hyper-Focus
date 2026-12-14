// Sonnet 5.5 — Hyper Focus 0.3.7 service batch ("batch 3"), 2026-12-14 ~18:01 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See README-037-batch3.md in this directory for the patches and notes.
// This file: PolicyScheduler.kt — full replacement.
//  - lastScheduledTriggerMs and hasPendingAlarm REMOVED (the cache was lost on
//    process death, and with it the boundary).
//  - Every call re-arms the alarm (setAlarmClock with an equal PendingIntent
//    replaces the old one).
//  - setAlarmClock is tried first; fallback to setAndAllowWhileIdle ONLY on
//    SecurityException. canScheduleExactAlarms is NOT checked.
//  - forceReschedule is kept only so existing call sites compile (no effect).
// FEREYDOUN'S VERIFICATION (2026-12-14): hasPendingAlarm has NO other call
// sites in the repo (only its definition + the scheduleNext call in 0.3.6),
// so removing it is safe. scheduleFallback's call signature is unchanged
// (context, delayMs = 60_000L); PolicyCoordinator.reconcile calls
// scheduleFallback(appContext) — compiles.
package ir.night.guard

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

private const val TAG = "GuardPolicy"

object PolicyScheduler {
    const val ACTION = "ir.night.guard.POLICY_ALARM"
    private const val REQUEST_CODE = 1001
    private const val REQUEST_CODE_SHOW = 1002
    private const val FALLBACK_DELAY_MS = 60_000L

    private fun alarmIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun showIntent(context: Context): PendingIntent =
        PendingIntent.getActivity(
            context.applicationContext,
            REQUEST_CODE_SHOW,
            Intent(context.applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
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
     * Always re-arms: there is no in-memory "already scheduled" cache (it was lost on process death,
     * and the boundary with it). Re-setting an alarm with an equal PendingIntent replaces the old one.
     * [forceReschedule] is kept only so existing call sites compile.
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
        try {
            alarm.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent(context)), pending)
            Log.i(TAG, "Scheduled boundary via setAlarmClock at $triggerMs (in ${(triggerMs - nowMs) / 1000L}s)")
        } catch (e: SecurityException) {
            Log.w(TAG, "setAlarmClock refused; falling back to setAndAllowWhileIdle at $triggerMs", e)
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
        }
    }
}
