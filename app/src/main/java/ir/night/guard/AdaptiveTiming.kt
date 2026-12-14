package ir.night.guard

import kotlin.math.roundToLong

/**
 * Adaptive latency estimator (EWMA + rolling p95) for lock-screen and HOME-to-launcher delays.
 * Self-tunes per device (e.g. POCO/HyperOS vs Pixel) while staying strictly within safe bounds.
 */
class AdaptiveTimingEstimator(
    private val defaultMs: Long,
    private val minMs: Long,
    private val maxMs: Long,
    private val marginMs: Long,
    private val alpha: Double = 0.25,
    private val windowSize: Int = 16
) {
    private val samples = ArrayDeque<Long>(windowSize)
    private var ewma: Double = defaultMs.toDouble()

    @Synchronized
    fun record(latencyMs: Long): Long {
        if (latencyMs <= 0L || latencyMs > MAX_PLAUSIBLE_SAMPLE_MS) return currentDelayMs()
        val clamped = latencyMs.coerceIn(minMs / 2, maxMs)
        if (samples.size >= windowSize) samples.removeFirst()
        samples.addLast(clamped)
        ewma = if (samples.size == 1) {
            clamped.toDouble()
        } else {
            alpha * clamped + (1.0 - alpha) * ewma
        }
        return currentDelayMs()
    }

    @Synchronized
    fun restore(persistedDelayMs: Long) {
        if (persistedDelayMs in minMs..maxMs) {
            ewma = (persistedDelayMs - marginMs).coerceAtLeast(minMs / 2).toDouble()
        }
    }

    @Synchronized
    fun currentDelayMs(): Long {
        if (samples.isEmpty()) return (ewma.roundToLong() + marginMs).coerceIn(minMs, maxMs)
        val sorted = samples.sorted()
        val p95Index = ((sorted.size - 1) * 0.95).toInt().coerceIn(0, sorted.lastIndex)
        val p95 = sorted[p95Index]
        val estimate = maxOf(ewma.roundToLong(), p95) + marginMs
        return estimate.coerceIn(minMs, maxMs)
    }

    @Synchronized
    fun sampleCount(): Int = samples.size

    companion object {
        private const val MAX_PLAUSIBLE_SAMPLE_MS = 5_000L
        const val DEFAULT_HOME_TO_LOCK_MS = 300L
        const val DEFAULT_LOCK_RETRY_MS = 285L

        fun forHomeToLock() = AdaptiveTimingEstimator(
            defaultMs = DEFAULT_HOME_TO_LOCK_MS,
            minMs = 120L,
            maxMs = 600L,
            marginMs = 50L
        )

        fun forLockRetry() = AdaptiveTimingEstimator(
            defaultMs = DEFAULT_LOCK_RETRY_MS,
            minMs = 180L,
            maxMs = 650L,
            marginMs = 60L
        )
    }
}
