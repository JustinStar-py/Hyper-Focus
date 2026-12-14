package ir.night.guard

import android.os.SystemClock
import android.telecom.Call
import android.telecom.CallScreeningService
import android.util.Log
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Bounded in-memory tracker for Android DND-style repeated calls:
 * if the same normalized phone number rings a second time within [windowMs] (default 3 minutes),
 * it is allowed through when the user opted into [ProtectionSettings.allowRepeatedCalls].
 * Stores only SHA-256 digests (never plaintext numbers) and evicts expired entries.
 */
internal class RepeatedCallTracker(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val maxEntries: Int = MAX_ENTRIES
) {
    private val recentByHash = LinkedHashMap<String, Long>(16, 0.75f, true)

    /**
     * Records a rejected call attempt from [rawNumber] at [nowElapsedMs].
     * Returns true if this caller already rang within [windowMs] (repeated urgent call -> allow!).
     */
    @Synchronized
    fun checkAndRecord(rawNumber: String?, nowElapsedMs: Long): Boolean {
        val normalized = normalizeNumber(rawNumber) ?: return false
        evictExpiredLocked(nowElapsedMs)
        val key = sha256(normalized)
        val previous = recentByHash[key]
        if (previous != null && nowElapsedMs - previous in 0L..windowMs) {
            // Repeated call within window: consume entry so a later unrelated call restarts the window.
            recentByHash.remove(key)
            return true
        }
        recentByHash[key] = nowElapsedMs
        while (recentByHash.size > maxEntries) {
            val eldest = recentByHash.entries.iterator().next().key
            recentByHash.remove(eldest)
        }
        return false
    }

    @Synchronized
    fun clear() = recentByHash.clear()

    private fun evictExpiredLocked(nowElapsedMs: Long) {
        val it = recentByHash.entries.iterator()
        while (it.hasNext()) {
            val age = nowElapsedMs - it.next().value
            if (age < 0L || age > windowMs) it.remove()
        }
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 3L * 60_000L
        const val MAX_ENTRIES = 64

        fun normalizeNumber(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val digits = buildString(raw.length) {
                for (c in raw) {
                    when (c) {
                        in '0'..'9' -> append(c)
                        in '۰'..'۹' -> append(('0'.code + (c.code - '۰'.code)).toChar())
                        in '٠'..'٩' -> append(('0'.code + (c.code - '٠'.code)).toChar())
                    }
                }
            }
            if (digits.length < 4) return null
            // Compare last 10 digits so +98912... and 0912... match consistently.
            return if (digits.length > 10) digits.takeLast(10) else digits
        }

        private fun sha256(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(StandardCharsets.UTF_8))
            val hex = CharArray(digest.size * 2)
            val alphabet = "0123456789abcdef"
            for (i in digest.indices) {
                val v = digest[i].toInt() and 0xFF
                hex[i * 2] = alphabet[v ushr 4]
                hex[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(hex)
        }
    }
}

class FocusCallScreeningService : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        if (details.callDirection != Call.Details.DIRECTION_INCOMING) return
        val reject = try {
            val controller = GuardRuntime.coordinator(this)
            val snapshot = controller.snapshot(persistClock = false)
            val baseReject = snapshot.settings.rejectCalls &&
                snapshot.strictFocusActive &&
                !details.hasProperty(Call.Details.PROPERTY_NETWORK_IDENTIFIED_EMERGENCY_CALL)
            if (baseReject && snapshot.settings.allowRepeatedCalls) {
                val repeated = repeatedCalls.checkAndRecord(
                    details.handle?.schemeSpecificPart,
                    SystemClock.elapsedRealtime()
                )
                !repeated
            } else {
                baseReject
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Call screening evaluation failed", t)
            runCatching { GuardRuntime.coordinator(applicationContext).store.recordError("onScreenCall", t) }
            false
        }
        Log.d(TAG, "onScreenCall: reject=$reject")
        respondToCall(
            details,
            CallResponse.Builder()
                .setDisallowCall(reject)
                .setRejectCall(reject)
                .build()
        )
    }

    companion object {
        private const val TAG = "GuardPolicy"
        internal val repeatedCalls = RepeatedCallTracker()
    }
}
