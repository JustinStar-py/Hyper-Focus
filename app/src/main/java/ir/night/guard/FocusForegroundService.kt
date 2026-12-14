package ir.night.guard

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Session-scoped specialUse Foreground Service (raises OOM priority during active focus sessions)
 * and persistent status notification provider.
 *
 * Always satisfies Android's startForegroundService() contract by calling startForeground() before
 * deciding to stopSelf(), avoiding ForegroundServiceDidNotStartInTimeException crashes at boundaries.
 */
class FocusForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    private fun enterForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                STATUS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(STATUS_NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundClean() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        var foregroundStarted = false
        try {
            val controller = GuardRuntime.coordinator(this)
            val snapshot = controller.snapshot(persistClock = false)
            val notification = buildStatusNotification(this, snapshot)
            // Always enter foreground first to honor startForegroundService() contract even if
            // the session ended just milliseconds before onStartCommand executed.
            enterForeground(notification)
            foregroundStarted = true
            if (!snapshot.running) {
                Log.d(TAG, "FocusForegroundService started with no active session; stopping cleanly")
                stopForegroundClean()
                return START_NOT_STICKY
            }
            Log.i(TAG, "FocusForegroundService running (strict=${snapshot.strictFocusActive})")
            return START_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "FocusForegroundService start failed", t)
            runCatching { GuardRuntime.coordinator(applicationContext).store.recordError("FocusForegroundService", t) }
            if (!foregroundStarted) {
                runCatching { enterForeground(buildFallbackNotification(this)) }
            }
            runCatching { stopForegroundClean() }.onFailure { stopSelf() }
            return START_NOT_STICKY
        }
    }

    companion object {
        const val TAG = "GuardPolicy"
        const val CHANNEL_ID = GuardNotifier.STATUS_CHANNEL_ID
        const val STATUS_NOTIFICATION_ID = GuardNotifier.STATUS_NOTIFICATION_ID

        fun ensureStatusChannel(context: Context) = GuardNotifier.ensureStatusChannel(context)

        private fun buildFallbackNotification(context: Context): Notification {
            GuardNotifier.ensureStatusChannel(context)
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_moon)
                .setContentTitle("هایپر فوکوس")
                .setContentText("در حال همگام‌سازی وضعیت محافظت…")
                .setContentIntent(GuardNotifier.openMainIntent(context, GuardNotifier.RC_STATUS_OPEN))
                .build()
        }

        fun buildStatusNotification(
            context: Context,
            snapshot: ProtectionSnapshot
        ): Notification {
            GuardNotifier.ensureStatusChannel(context)
            val contentIntent = GuardNotifier.openMainIntent(context, GuardNotifier.RC_STATUS_OPEN)
            val count = snapshot.activePlans.size
            val title = when {
                snapshot.timerActive -> "تایمر یک‌باره فعال است"
                count == 1 -> "طرح ${snapshot.activePlans.first().name} فعال است"
                count > 1 -> "$count طرح هم‌زمان فعال‌اند".fa()
                // Active plans imply a loaded list, so this only shows when nothing is running.
                snapshot.failOpenProblem != null -> "طرح‌ها بارگذاری نشدند"
                else -> "محافظت روشن است"
            }
            val text = when {
                snapshot.timerActive -> "پایان تایمر در ${clock(snapshot.now.plusMillis(snapshot.timerRemainingMillis))}"
                snapshot.running -> snapshot.nextBoundary?.let { "تغییر بعدی در ${clock(it)}" }
                    ?: "محافظت به‌صورت پیوسته فعال است."
                snapshot.failOpenProblem != null -> "طرح‌های زمان‌بندی‌شده اعمال نمی‌شوند. برنامه را باز کن."
                else -> snapshot.nextPlan?.let { "طرح بعدی، ${it.plan.name} در ${clock(it.start)}" }
                    ?: "طرح روشنی وجود ندارد."
            }
            return Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_moon)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(contentIntent)
                .build()
        }

        /**
         * Syncs the FGS (active during focus sessions only) and persistent status notification (when armed or in-session).
         * Defensively catches ForegroundServiceStartNotAllowedException on API 31+ background starts.
         */
        fun sync(context: Context, snapshot: ProtectionSnapshot) {
            val app = context.applicationContext
            if (snapshot.running) {
                val intent = Intent(app, FocusForegroundService::class.java)
                val started = runCatching {
                    app.startForegroundService(intent)
                    true
                }.getOrElse { t ->
                    Log.w(TAG, "Could not start FocusForegroundService from current state; falling back to status notification", t)
                    false
                }
                if (!started) {
                    GuardNotifier.notifySafe(app, STATUS_NOTIFICATION_ID, buildStatusNotification(app, snapshot), "status")
                }
                return
            }

            // Outside active focus sessions, stop the FGS so it does not run unnecessarily.
            runCatching { app.stopService(Intent(app, FocusForegroundService::class.java)) }
            if (snapshot.settings.masterEnabled) {
                GuardNotifier.notifySafe(app, STATUS_NOTIFICATION_ID, buildStatusNotification(app, snapshot), "armed status")
            } else {
                GuardNotifier.cancelSafe(app, STATUS_NOTIFICATION_ID)
            }
        }
    }
}
