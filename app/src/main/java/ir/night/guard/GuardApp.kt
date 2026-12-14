package ir.night.guard

import android.app.Application
import android.util.Log

/**
 * Lightweight Application entry point.
 * Logs previous process exit reasons (API 30+) on startup and registers the instant
 * accessibility revocation observer; policy reconciliation still runs lazily on demand.
 */
class GuardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            GuardRuntime.logLastProcessExit(this)
            GuardHeartbeat.registerAccessibilityObserver(this)
        } catch (t: Throwable) {
            Log.w("GuardPolicy", "GuardApp initialization failed", t)
        }
    }
}
