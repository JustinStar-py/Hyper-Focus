// Sonnet 5.5 — Hyper Focus 0.3.7 heartbeat wiring ("batch 2b"), 2026-12-14 ~17:12 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See README-037-batch2b.md in this directory for the patches, test notes and
// the open product question.
// This file: GuardHeartbeat.kt — full replacement. New: fail-open alert with
// its own notification ID (2003), white moon icon (R.drawable.ic_stat_moon),
// heartbeat keeps ticking while fail-open even when monitor is off.
// FEREYDOUN'S VERIFICATION (against 0.3.6 + batch 1/2, 2026-12-14):
//  - R.drawable.ic_stat_moon exists (0.3.4 notification icon) — Sonnet's
//    assumption holds. The alert icon fix (was R.mipmap.ic_launcher) is
//    included here.
//  - sync() has a single call site (PolicyCoordinator.reconcile) — signature
//    unchanged (context, snapshot), so no call-site change needed.
//  - FAIL_OPEN_NOTIFICATION_ID = 2003 is new and does not collide (2001 =
//    status, 2002 = accessibility alert, 1003 = heartbeat request code).
//  - postFailOpenAlert re-posts on every sync while the state lasts
//    (setOnlyAlertOnce prevents re-buzzing; a dismissed alert returns at the
//    next reconcile/heartbeat, ~30 min) — Sonnet flags this; if annoying,
//    setOngoing(true) or a longer interval.
package ir.night.guard

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log

/**
 * Always-armed liveness monitor using a separate INEXACT alarm while protection is active.
 * Never claims to restart or rebind FocusAccessibilityService (only system_server can bind it).
 * Detects silent death / revocation and notifies the user — never firing when protection is legitimately off.
 *
 * Also owns the fail-open alert: plans could not be read and none are loaded, so scheduled plans
 * are not enforced. That state is not "legitimately off", so it keeps the heartbeat ticking too.
 */
object GuardHeartbeat {
    private const val TAG = "GuardPolicy"
    const val ACTION = "ir.night.guard.HEARTBEAT_ALARM"
    const val ALERT_CHANNEL_ID = "night_sleep_guard_alert_channel"
    private const val REQUEST_CODE = 1003
    private const val ALERT_NOTIFICATION_ID = 2002
    private const val FAIL_OPEN_NOTIFICATION_ID = 2003
    private const val SESSION_INTERVAL_MS = 15L * 60_000L
    private const val ARMED_INTERVAL_MS = 30L * 60_000L

    private fun heartbeatIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            REQUEST_CODE,
            Intent(context.applicationContext, BootAndAlarmReceiver::class.java).setAction(ACTION),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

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
            Log.w(
                TAG,
                "Heartbeat detected missing accessibility protection: focusAlive=$focusAlive " +
                    "enabledInSettings=$enabledInSettings active=${snapshot.running}"
            )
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

    fun ensureAlertChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "هشدار توقف محافظ",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "اطلاع‌رسانی در صورت غیرفعال یا متوقف شدن سرویس دسترسی هایپر فوکوس"
        }
        manager.createNotificationChannel(channel)
    }

    private fun postProtectionStoppedAlert(context: Context, enabledInSettings: Boolean) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureAlertChannel(context)

        val targetIntent = if (!enabledInSettings) {
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        } else {
            Intent(context, MainActivity::class.java)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        val contentIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE + 1,
            targetIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val body = if (!enabledInSettings) {
            "سرویس دسترسی‌پذیری هایپر فوکوس غیرفعال شده است. برای ادامه محافظت، فقط دوباره آن را روشن کن."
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
        runCatching { manager.notify(ALERT_NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Failed to post heartbeat alert notification", it) }
    }

    /**
     * Plans unreadable + empty list = fail-open. Posted on every sync while the state lasts (a dismissed
     * alert comes back at the next reconcile/heartbeat); setOnlyAlertOnce keeps it from re-buzzing.
     */
    private fun postFailOpenAlert(context: Context, problem: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureAlertChannel(context)
        val contentIntent = PendingIntent.getActivity(
            context,
            REQUEST_CODE + 2,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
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
        runCatching { manager.notify(FAIL_OPEN_NOTIFICATION_ID, notification) }
            .onFailure { Log.w(TAG, "Failed to post fail-open alert notification", it) }
    }

    private fun cancelFailOpenAlert(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(FAIL_OPEN_NOTIFICATION_ID) }
    }

    fun cancelAlert(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(ALERT_NOTIFICATION_ID) }
    }

    private fun isAccessibilityEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val flat = ComponentName(context, FocusAccessibilityService::class.java).flattenToString()
        val shortFlat = ComponentName(context, FocusAccessibilityService::class.java).flattenToShortString()
        return enabled.split(':').any { it.equals(flat, ignoreCase = true) || it.equals(shortFlat, ignoreCase = true) }
    }
}
