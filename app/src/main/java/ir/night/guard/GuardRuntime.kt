package ir.night.guard

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Process-wide lazy runtime holding serialized background executors and the shared coordinator.
 * Avoids unbounded raw threads and guarantees main-thread responsiveness.
 */
object GuardRuntime {
    private const val TAG = "GuardPolicy"
    private const val SELF_DIALOG_WINDOW_MS = 20_000L

    @Volatile
    private var coordinatorInstance: PolicyCoordinator? = null

    @Volatile
    var focusService: FocusAccessibilityService? = null

    @Volatile
    private var exitLogged: Boolean = false

    @Volatile
    private var selfSystemDialogUntilElapsed: Long = 0L

    /**
     * Marks a brief window (max 20s) during which Hyper Focus itself launched a system
     * permission or role dialog (e.g. ROLE_CALL_SCREENING, READ_CONTACTS, POST_NOTIFICATIONS).
     * Cleared immediately when MainActivity resumes or receives the result.
     */
    fun beginSelfSystemDialog(
        nowElapsed: Long = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L),
        windowMs: Long = SELF_DIALOG_WINDOW_MS
    ) {
        selfSystemDialogUntilElapsed = nowElapsed + windowMs
    }

    fun endSelfSystemDialog() {
        selfSystemDialogUntilElapsed = 0L
    }

    fun isSelfSystemDialogActive(
        nowElapsed: Long = runCatching { android.os.SystemClock.elapsedRealtime() }.getOrDefault(0L)
    ): Boolean {
        val until = selfSystemDialogUntilElapsed
        return until > 0L && nowElapsed in 0L..until
    }

    val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** Serializes policy persistence, SharedPreferences/AtomicFile writes, and reconcile work off the UI thread. */
    val policyExecutor: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "guard-policy").apply { isDaemon = true }
        }
    }

    /** Separate lightweight executor for UI app icon/label decoding so it never stalls policy commits. */
    val iconExecutor: ExecutorService by lazy {
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "guard-ui-icons").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        }
    }

    fun coordinator(context: Context): PolicyCoordinator {
        return coordinatorInstance ?: synchronized(this) {
            coordinatorInstance ?: PolicyCoordinator(context.applicationContext).also {
                coordinatorInstance = it
            }
        }
    }

    internal fun resetForTests() {
        synchronized(this) {
            coordinatorInstance = null
            focusService = null
            selfSystemDialogUntilElapsed = 0L
        }
    }

    fun isUserUnlocked(context: Context): Boolean {
        val userManager = context.getSystemService(UserManager::class.java)
        return userManager?.isUserUnlocked == true
    }

    /** Execute a policy task on policyExecutor, catching and persisting any Throwable. */
    fun runPolicySafe(context: Context, tag: String, block: () -> Unit) {
        val appContext = context.applicationContext
        policyExecutor.execute {
            try {
                block()
            } catch (t: Throwable) {
                Log.e(TAG, "Policy task failed ($tag)", t)
                runCatching { coordinator(appContext).store.recordError("exec:$tag", t) }
            }
        }
    }

    /**
     * Log recent process exit reasons (API 30+) to distinguish
     * REASON_CRASH vs SIGKILL/LMK vs force-stop/user-requested on HyperOS.
     */
    fun logLastProcessExit(context: Context) {
        if (exitLogged || Build.VERSION.SDK_INT < 30) return
        exitLogged = true
        try {
            val am = context.getSystemService(ActivityManager::class.java) ?: return
            val reasons = am.getHistoricalProcessExitReasons(context.packageName, 0, 3)
            if (reasons.isEmpty()) {
                Log.i(TAG, "ProcessExitInfo: no historical exits recorded")
                return
            }
            for (info in reasons) {
                val msg = "reason=${exitReasonName(info.reason)}(${info.reason}) " +
                    "status=${info.status} importance=${info.importance} " +
                    "ts=${info.timestamp} desc=${info.description}"
                Log.i(TAG, "ProcessExitInfo: $msg")
                runCatching { coordinatorInstance?.store?.recordDiagnostic("I", "exit-info", msg) }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read ProcessExitInfo", t)
        }
    }

    private fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        else -> "UNKNOWN"
    }
}
