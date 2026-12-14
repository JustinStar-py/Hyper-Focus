package ir.night.guard

import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.format.DateTimeFormatter
import org.json.JSONArray
import org.json.JSONObject

/**
 * Bounded persistent ring buffer (last [CAPACITY] diagnostic events) stored via [AtomicFile]
 * in device-protected storage. Enables post-mortem triage on devices like POCO/HyperOS
 * without keeping unbounded log files or sensitive user data.
 */
data class DiagnosticEvent(
    val wallMs: Long,
    val elapsedMs: Long,
    val level: String,
    val source: String,
    val message: String
)

class DiagnosticLog(private val file: File?) {
    private val ring = ArrayDeque<DiagnosticEvent>(CAPACITY)
    private var loaded = false

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        val target = file ?: return
        if (!target.exists()) return
        runCatching {
            val raw = String(AtomicFile(target).readFully(), StandardCharsets.UTF_8)
            val arr = JSONArray(raw)
            val start = (arr.length() - CAPACITY).coerceAtLeast(0)
            for (i in start until arr.length()) {
                val o = arr.getJSONObject(i)
                ring.addLast(
                    DiagnosticEvent(
                        wallMs = o.optLong("w", 0L),
                        elapsedMs = o.optLong("e", 0L),
                        level = o.optString("l", "I"),
                        source = o.optString("s", ""),
                        message = o.optString("m", "")
                    )
                )
            }
        }.onFailure { Log.w(TAG, "Failed to read diagnostic ring buffer", it) }
    }

    @Synchronized
    fun record(
        level: String,
        source: String,
        message: String,
        wallMs: Long = System.currentTimeMillis(),
        elapsedMs: Long = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L),
        persist: Boolean = true
    ) {
        ensureLoadedLocked()
        if (ring.size >= CAPACITY) ring.removeFirst()
        ring.addLast(
            DiagnosticEvent(
                wallMs = wallMs,
                elapsedMs = elapsedMs,
                level = level.take(4),
                source = source.take(48),
                message = message.replace('\n', ' ').take(MAX_MESSAGE_CHARS)
            )
        )
        if (persist) persistLocked()
    }

    @Synchronized
    fun snapshot(): List<DiagnosticEvent> {
        ensureLoadedLocked()
        return ring.toList()
    }

    @Synchronized
    fun persistNow() {
        ensureLoadedLocked()
        persistLocked()
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            target.parentFile?.mkdirs()
            val arr = JSONArray()
            for (ev in ring) {
                arr.put(
                    JSONObject()
                        .put("w", ev.wallMs)
                        .put("e", ev.elapsedMs)
                        .put("l", ev.level)
                        .put("s", ev.source)
                        .put("m", ev.message)
                )
            }
            val atomic = AtomicFile(target)
            val out = atomic.startWrite()
            try {
                out.write(arr.toString().toByteArray(StandardCharsets.UTF_8))
                atomic.finishWrite(out)
            } catch (t: Throwable) {
                atomic.failWrite(out)
                throw t
            }
        }.onFailure { Log.w(TAG, "Failed to persist diagnostic ring buffer", it) }
    }

    fun formatReport(
        appVersion: String,
        extraHeaderLines: List<String> = emptyList()
    ): String = buildString {
        appendLine("Hyper Focus Diagnostic Report")
        appendLine("version=$appVersion sdk=${Build.VERSION.SDK_INT} model=${Build.MANUFACTURER}/${Build.MODEL}")
        for (line in extraHeaderLines) appendLine(line)
        val events = snapshot()
        appendLine("events=${events.size}/$CAPACITY")
        appendLine("---")
        val fmt = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(PolicyClock.zone)
        for (ev in events) {
            val ts = runCatching { fmt.format(Instant.ofEpochMilli(ev.wallMs)) }.getOrElse { ev.wallMs.toString() }
            appendLine("$ts [${ev.level}] (${ev.source}, +${ev.elapsedMs}ms): ${ev.message}")
        }
    }

    companion object {
        private const val TAG = "GuardPolicy"
        const val CAPACITY = 50
        private const val MAX_MESSAGE_CHARS = 240
    }
}
