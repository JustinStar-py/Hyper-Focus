package ir.night.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Single registry for all notification channel IDs, notification IDs, and PendingIntent request codes.
 * Prevents ID collisions across FocusForegroundService, GuardHeartbeat, and PolicyScheduler.
 */
object GuardNotifier {
    private const val TAG = "GuardPolicy"

    const val STATUS_CHANNEL_ID = "night_sleep_guard_channel"
    const val ALERT_CHANNEL_ID = "night_sleep_guard_alert_channel"

    // Notification IDs
    const val STATUS_NOTIFICATION_ID = 2001
    const val ALERT_NOTIFICATION_ID = 2002
    const val FAIL_OPEN_NOTIFICATION_ID = 2003

    // PendingIntent request codes
    const val RC_POLICY_ALARM = 1001
    const val RC_POLICY_SHOW = 1002
    const val RC_HEARTBEAT_ALARM = 1003
    const val RC_ALERT_OPEN = 1004
    const val RC_FAIL_OPEN = 1005
    const val RC_STATUS_OPEN = 2001

    fun ensureStatusChannel(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            STATUS_CHANNEL_ID,
            context.getString(R.string.guard_status_channel, context.getString(R.string.app_name)),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "اعلان فعال بودن طرح‌ها و وضعیت سرویس پس‌زمینه"
        }
        manager.createNotificationChannel(channel)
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

    fun openMainIntent(context: Context, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context.applicationContext,
            requestCode,
            Intent(context.applicationContext, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun openActivityIntent(context: Context, requestCode: Int, intent: Intent): PendingIntent =
        PendingIntent.getActivity(
            context.applicationContext,
            requestCode,
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    fun notifySafe(context: Context, id: Int, notification: Notification, label: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.notify(id, notification) }
            .onFailure { Log.w(TAG, "Failed to post $label notification", it) }
    }

    fun cancelSafe(context: Context, id: Int) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        runCatching { manager.cancel(id) }
    }
}
