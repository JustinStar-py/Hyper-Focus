// Sonnet 5.5 — Hyper Focus 0.3.7 heartbeat wiring ("batch 2b"), 2026-12-14 ~17:12 Tehran.
// Reconstructed from the LMArena page text; content verbatim. UNCOMPILED and UNTESTED.
// See README-037-batch2b.md in this directory for the patches, test notes and
// the open product question.
// This file: FocusForegroundService.kt — full replacement. Only the title/text
// branches for failOpenProblem were added vs 0.3.6; without them the status
// notification would say «محافظت روشن است / طرح روشنی وجود ندارد» while
// fail-open, which is misleading. If master is off, no status notification
// appears and only the heartbeat alert shows — deliberate.
// FEREYDOUN'S VERIFICATION: clock() exists (TimeText.kt); .fa() exists;
// sync() has a single call site (PolicyCoordinator.reconcile), signature
// unchanged.
package ir.night.guard

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Session-scoped specialUse Foreground Service (raises OOM priority during active focus sessions)
 * and M5 persistent status notification provider on the existing night_sleep_guard_channel.
 */
class FocusForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val controller = GuardRuntime.coordinator(this)
            val snapshot = controller.snapshot(persistClock = false)
            if (!snapshot.running) {
                Log.d(TAG, "FocusForegroundService started with no active session; stopping")
                stopSelf()
                return START_NOT_STICKY
            }
            val notification = buildStatusNotification(this, snapshot)
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(
                    STATUS_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(STATUS_NOTIFICATION_ID, notification)
            }
            Log.i(TAG, "FocusForegroundService running (strict=${snapshot.strictFocusActive})")
            return START_STICKY
        } catch (t: Throwable) {
            Log.e(TAG, "FocusForegroundService start failed", t)
            runCatching { GuardStore(applicationContext).recordError("FocusForegroundService", t) }
            stopSelf()
            return START_NOT_STICKY
        }
    }

    companion object {
        const val TAG = "GuardPolicy"
        const val CHANNEL_ID = "night_sleep_guard_channel"
        const val STATUS_NOTIFICATION_ID = 2001
        const val OPEN_APP_REQUEST_CODE = 2001

        fun ensureStatusChannel(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.guard_status_channel, context.getString(R.string.app_name)),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "اعلان فعال بودن طرح‌ها و وضعیت سرویس پس‌زمینه"
            }
            manager.createNotificationChannel(channel)
        }

        fun buildStatusNotification(
            context: Context,
            snapshot: ProtectionSnapshot
        ): Notification {
            ensureStatusChannel(context)
            val contentIntent = PendingIntent.getActivity(
                context,
                OPEN_APP_REQUEST_CODE,
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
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
                snapshot.running -> "تغییر بعدی در ${clock(snapshot.nextBoundary!!)}"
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
         * Syncs the FGS (active during focus sessions only) and M5 status notification (when armed or in-session).
         * Defensively catches ForegroundServiceStartNotAllowedException on API 31+ background starts.
         */
        fun sync(context: Context, snapshot: ProtectionSnapshot) {
            val app = context.applicationContext
            val manager = app.getSystemService(NotificationManager::class.java)
            if (snapshot.running) {
                val intent = Intent(app, FocusForegroundService::class.java)
                val started = runCatching {
                    app.startForegroundService(intent)
                    true
                }.getOrElse { t ->
                    Log.w(TAG, "Could not start FocusForegroundService from current state; falling back to status notification", t)
                    false
                }
                if (!started && manager != null) {
                    val notification = buildStatusNotification(app, snapshot)
                    runCatching { manager.notify(STATUS_NOTIFICATION_ID, notification) }
                }
                return
            }

            // Outside active focus sessions, stop the FGS so it does not run unnecessarily.
            runCatching { app.stopService(Intent(app, FocusForegroundService::class.java)) }
            if (snapshot.settings.masterEnabled && manager != null) {
                val notification = buildStatusNotification(app, snapshot)
                runCatching { manager.notify(STATUS_NOTIFICATION_ID, notification) }
                    .onFailure { Log.w(TAG, "Failed to post armed status notification", it) }
            } else {
                runCatching { manager?.cancel(STATUS_NOTIFICATION_ID) }
            }
        }
    }
}
