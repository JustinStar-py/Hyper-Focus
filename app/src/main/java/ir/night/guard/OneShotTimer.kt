package ir.night.guard

/** Millisecond values. A boot change invalidates the old elapsed-realtime deadline. */
internal data class OneShotTimer(
    val wallEnd: Long,
    val elapsedEnd: Long,
    val checkpoint: Long,
    val boot: Int,
    val savedRemaining: Long,
    val duration: Long
) {
    fun sameBoot(bootCount: Int, elapsed: Long) = boot == bootCount && elapsed >= checkpoint

    // See DelayDeadline: forward date + reboot is an accepted risk.
    fun remaining(wall: Long, elapsed: Long, bootCount: Int, suspect: Boolean): Long {
        // A corrupted negative duration must not make coerceIn throw (min > max).
        val total = duration.coerceAtLeast(0)
        val limit = if (savedRemaining < 0) total else savedRemaining.coerceIn(0, total)
        return when {
            sameBoot(bootCount, elapsed) -> elapsedEnd - elapsed
            // Different boot and the wall clock cannot be trusted: fail closed.
            // (Previously this branch required savedRemaining >= 0 and otherwise trusted the wall clock.)
            suspect -> limit - elapsed
            else -> wallEnd - wall
        }.coerceIn(0, limit)
    }
}

/** One reading of every clock the delay logic needs. Built by GuardStore.delayClock(). */
data class DelayClock(
    val wallMs: Long,
    val elapsedMs: Long,
    val boot: Int,
    val suspect: Boolean
)

/**
 * ACCEPTED RISK (product decision): time the phone is powered off counts toward the delay.
 * After a reboot only the wall clock is left. If the date is moved forward and the device is
 * rebooted before the first clockSuspect() check runs, isDue() can become true early.
 * In practice this needs adb, because Settings is blocked while sensitive protection is on.
 * OneShotTimer has the same exposure (the `else -> wallEnd - wall` branch of remaining()).
 */
/**
 * Deadline of a delayed (loosening) change. Same boot: monotonic elapsed time decides and the wall
 * clock is ignored, so changing the date cannot shorten the wait. After a reboot only the wall clock
 * is left, so a suspect clock keeps the request waiting.
 */
data class DelayDeadline(
    val dueWall: Long,
    val dueElapsed: Long,
    val createdElapsed: Long,
    val boot: Int,
    val delayMs: Long
) {
    fun sameBoot(c: DelayClock) = boot == c.boot && c.elapsedMs >= createdElapsed

    fun isDue(c: DelayClock): Boolean = when {
        sameBoot(c) -> c.elapsedMs >= dueElapsed
        c.suspect -> false
        else -> c.wallMs >= dueWall
    }

    /** For display only. */
    fun remainingMs(c: DelayClock): Long {
        val left = if (sameBoot(c)) dueElapsed - c.elapsedMs else dueWall - c.wallMs
        return left.coerceIn(0, delayMs.coerceAtLeast(0))
    }

    companion object {
        fun start(c: DelayClock, delayMs: Long) =
            DelayDeadline(c.wallMs + delayMs, c.elapsedMs + delayMs, c.elapsedMs, c.boot, delayMs)
    }
}
