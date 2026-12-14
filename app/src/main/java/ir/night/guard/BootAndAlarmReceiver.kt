package ir.night.guard

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Reschedules focus boundaries after reboot, alarms, heartbeat, and clock changes. */
class BootAndAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val appContext = context.applicationContext
        val pending = goAsync()
        GuardRuntime.policyExecutor.execute {
            var reconciled = false
            try {
                Log.i(TAG, "Received broadcast: $action")
                GuardRuntime.logLastProcessExit(appContext)
                val controller = GuardRuntime.coordinator(appContext)
                if (action == GuardHeartbeat.ACTION) {
                    GuardHeartbeat.onHeartbeatFired(appContext, controller)
                    reconciled = true
                    return@execute
                }
                val forceApply = action in FORCE_APPLY_ACTIONS
                controller.reconcile("boot-or-alarm:$action", forceApply = forceApply)
                reconciled = true
            } catch (t: Throwable) {
                Log.e(TAG, "Reconciliation failed for $action", t)
                runCatching { GuardRuntime.coordinator(appContext).store.recordError("receiver:$action", t) }
            } finally {
                // Guarantee the alarm chain never dies even if reconcile() threw before scheduling.
                if (!reconciled) {
                    runCatching {
                        PolicyScheduler.scheduleFallback(appContext)
                    }.onFailure { Log.e(TAG, "Fallback alarm arming failed", it) }
                }
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "BootAndAlarm"
        private val FORCE_APPLY_ACTIONS = setOf(
            PolicyScheduler.ACTION,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED
        )
    }
}
