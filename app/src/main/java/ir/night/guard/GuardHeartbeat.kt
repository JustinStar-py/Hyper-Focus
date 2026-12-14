package ir.night.guard

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.provider.Settings
import android.util.Log

/**
 * Always-armed liveness monitor using:
 *  1) A ContentObserver on ENABLED_ACCESSIBILITY_SERVICES for instant revocation detection while
 *     the app process is alive (including volume-key accessibility shortcut disabling).
 *  2) A separate INEXACT heartbeat alarm while protection is active or fail-open.
 *
 * Also owns the fail-open alert: plans could not be read and none are loaded, so scheduled plans
 * are not enforced.
 */
object GuardHeartbeat {
    private const val TAG = "GuardPolicy"
    const val ACTION = "ir.night.guard.HEARTBEAT_ALARM"
    const val ALERT_CHANNEL_ID = GuardNotifier.ALERT_CHANNEL_ID
    private const val SESSION_INTERVAL_MS = 15L * 60_000L
    private const val ARMED_INTERVAL_MS = 30L * 60_000L

    @Volatile
    private var observerRegistered = false

    private fun heartbeatIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            GuardNotifier.RC_HEARTBEAT_ALARM,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * Watches Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES so disabling the service via Settings
     * or via the hardware volume-key accessibility shortcut raises an immediate alert.
     */
    fun registerAccessibilityObserver(context: Context) {
        if (observerRegistered) return
        val app = context.applicationContext
        val uri = Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return
        runCatching {
            val observer = object : ContentObserver(GuardRuntime.mainHandler) {
                override fun onChange(selfChange: Boolean) {
                    GuardRuntime.runPolicySafe(app, "a11y-setting-observer") {
                        val enabled = isAccessibilityEnabledInSettings(app)
                        val controller = GuardRuntime.coordinator(app)
                        val snapshot = controller.snapshot(persistClock = false)
                        if (snapshot.monitor && !enabled) {
                            Log.w(TAG, "Instant observer detected accessibility revocation!")
                            controller.store.recordDiagnostic("W", "a11y-observer", "Accessibility service disabled in Settings")
                            postProtectionStoppedAlert(app, enabledInSettings = false)
                        } else if (enabled && GuardRuntime.focusService != null) {
                            cancelAlert(app)
                        }
                    }
                }
            }
            app.contentResolver.registerContentObserver(uri, false, observer)
            observerRegistered = true
        }.onFailure { Log.w(TAG, "Could not register accessibility ContentObserver", it) }
    }

    /** Called immediately from FocusAccessibilityService.onDestroy() to avoid waiting for the next heartbeat. */
    fun onAccessibilityDisconnected(context: Context, snapshot: ProtectionSnapshot) {
        if (!snapshot.monitor) {
            cancelAlert(context)
            return
        }
        val enabledInSettings = isAccessibilityEnabledInSettings(context)
        Log.w(TAG, "Accessibility service disconnected while monitor=true (enabledInSettings=$enabledInSettings)")
        runCatching {
            GuardRuntime.coordinator(context).store.recordDiagnostic(
                "W", "a11y-disconnect", "service destroyed; enabledInSettings=$enabledInSettings"
            )
        }
        postProtectionStoppedAlert(context, enabledInSettings)
    }

    fun sync(context: Context, snapshot: ProtectionSnapshot) {
        val failOpen = snapshot.failOpenProblem
        if (failOpen != null) postFailOpenAlert(context, failOpen) else cancelFailOpenAlert(context)

        // The accessibility alert only makes sense while there is something to enforce.
        if (!snapshot.monitor) cancelAlert(context)

        if (!snapshot.monitor && failOpen == null) {
            cancel(context)
            return
        }
        val intervalMs = if (snapshot.running) SESSION_INTERVAL_MS else ARMED_INTERVAL_MS
        scheduleNext(context, intervalMs)
        if (GuardRuntime.focusService != null) {
            cancelAlert(context)
        }
    }

    fun onHeartbeatFired(context: Context, controller: PolicyCoordinator) {
        val focusAlive = GuardRuntime.focusService != null
        val enabledInSettings = isAccessibilityEnabledInSettings(context)
        controller.store.recordHeartbeat(focusAlive = focusAlive)
        Log.i(TAG, "Heartbeat fired: focusAlive=$focusAlive enabledInSettings=$enabledInSettings")

        val snapshot = controller.reconcile("heartbeat", forceApply = true)
        val expectProtection = snapshot.monitor
        if (expectProtection && (!focusAlive || !enabledInSettings)) {
            val msg = "focusAlive=$focusAlive enabledInSettings=$enabledInSettings active=${snapshot.running}"
            Log.w(TAG, "Heartbeat detected missing accessibility protection: $msg")
            controller.store.recordDiagnostic("W", "heartbeat", msg)
            postProtectionStoppedAlert(context, enabledInSettings)
        } else {
            cancelAlert(context)
        }
    }

    private fun scheduleNext(context: Context, delayMs: Long) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        val triggerMs = System.currentTimeMillis() + delayMs
        // Separate inexact alarm: does not set a status-bar alarm clock icon and survives Doze maintenance windows.
        runCatching {
            alarm.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, heartbeatIntent(context))
            Log.d(TAG, "Scheduled heartbeat in ${delayMs / 60_000L}m")
        }.onFailure { Log.w(TAG, "Failed to schedule heartbeat alarm", it) }
    }

    fun cancel(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        alarm.cancel(heartbeatIntent(context))
    }

    fun ensureAlertChannel(context: Context) = GuardNotifier.ensureAlertChannel(context)

    private fun postProtectionStoppedAlert(context: Context, enabledInSettings: Boolean) {
        GuardNotifier.ensureAlertChannel(context)
        val targetIntent = if (!enabledInSettings) {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        } else {
            Intent(context, MainActivity::class.java)
        }
        val contentIntent = GuardNotifier.openActivityIntent(context, GuardNotifier.RC_ALERT_OPEN, targetIntent)
        val body = if (!enabledInSettings) {
            "سرویس دسترسی‌پذیری هایپر فوکوس غیرفعال شده است. برای ادامه محافظت، دوباره آن را روشن کن."
        } else {
            "سرویس دسترسی‌پذیری هایپر فوکوس توسط سیستم متوقف شده است. برنامه را باز کن یا سرویس را مجدداً فعال کن."
        }
        val notification = Notification.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_moon)
            .setContentTitle("محافظ هایپر فوکوس متوقف شده است")
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        GuardNotifier.notifySafe(context, GuardNotifier.ALERT_NOTIFICATION_ID, notification, "heartbeat alert")
    }

    /**
     * Plans unreadable + empty list = fail-open. Posted on every sync while the state lasts;
     * setOnlyAlertOnce keeps it from re-buzzing.
     */
    private fun postFailOpenAlert(context: Context, problem: String) {
        GuardNotifier.ensureAlertChannel(context)
        val contentIntent = GuardNotifier.openMainIntent(context, GuardNotifier.RC_FAIL_OPEN)
        val body = "طرح‌ها خوانده نشدند و طرح‌های زمان‌بندی‌شده اعمال نمی‌شوند. " +
            "برنامه را باز کن و طرح‌ها را بررسی کن.\n$problem"
        val notification = Notification.Builder(context, ALERT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_moon)
            .setContentTitle("طرح‌های هایپر فوکوس بارگذاری نشدند")
            .setContentText("طرح‌های زمان‌بندی‌شده اعمال نمی‌شوند.")
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
        GuardNotifier.notifySafe(context, GuardNotifier.FAIL_OPEN_NOTIFICATION_ID, notification, "fail-open alert")
    }

    private fun cancelFailOpenAlert(context: Context) {
        GuardNotifier.cancelSafe(context, GuardNotifier.FAIL_OPEN_NOTIFICATION_ID)
    }

    fun cancelAlert(context: Context) {
        GuardNotifier.cancelSafe(context, GuardNotifier.ALERT_NOTIFICATION_ID)
    }

    internal fun isAccessibilityEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val flat = ComponentName(context, FocusAccessibilityService::class.java).flattenToString()
        val shortFlat = ComponentName(context, FocusAccessibilityService::class.java).flattenToShortString()
        return enabled.split(':').any { it.equals(flat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true) }
    }
}
