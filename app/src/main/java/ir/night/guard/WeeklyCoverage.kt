package ir.night.guard

import java.time.DayOfWeek
import java.time.LocalTime

/**
 * Exact weekly schedule interval arithmetic over the 10,080-minute week circle
 * (Monday 00:00 = 0 .. Sunday 23:59 = 10,079).
 *
 * Replaces conservative day-anchor comparisons with exact sweep-line interval union and
 * two-pointer subset checks, supporting midnight crossings, week wrap-around, and
 * multi-plan union coverage.
 */
data class MinuteInterval(val start: Int, val end: Int) : Comparable<MinuteInterval> {
    init {
        require(start in 0 until WEEK_MINUTES && end in (start + 1)..WEEK_MINUTES) {
            "Invalid minute interval [$start, $end)"
        }
    }

    override fun compareTo(other: MinuteInterval): Int {
        val byStart = start.compareTo(other.start)
        return if (byStart != 0) byStart else end.compareTo(other.end)
    }

    companion object {
        const val DAY_MINUTES = 1_440
        const val WEEK_MINUTES = 7 * DAY_MINUTES
    }
}

/** Normalized (sorted, disjoint, non-adjacent) union of half-open minute intervals [start, end). */
class WeeklyIntervalSet private constructor(val intervals: List<MinuteInterval>) {
    val isEmpty: Boolean get() = intervals.isEmpty()

    /** Total covered minutes in the week (0..10,080). */
    fun totalMinutes(): Int = intervals.sumOf { it.end - it.start }

    /** Exact O(n + m) two-pointer check: true iff every minute in [other] is covered by this set. */
    fun containsAll(other: WeeklyIntervalSet): Boolean {
        if (other.intervals.isEmpty()) return true
        if (intervals.isEmpty()) return false
        var i = 0
        val mine = intervals
        for (req in other.intervals) {
            while (i < mine.size && mine[i].end <= req.start) i++
            if (i >= mine.size) return false
            val cur = mine[i]
            if (cur.start > req.start || cur.end < req.end) return false
        }
        return true
    }

    /** Exact point query for minute-of-week m in 0 until 10,080 using binary search. */
    operator fun contains(minuteOfWeek: Int): Boolean {
        var lo = 0
        var hi = intervals.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val iv = intervals[mid]
            when {
                minuteOfWeek < iv.start -> hi = mid - 1
                minuteOfWeek >= iv.end -> lo = mid + 1
                else -> return true
            }
        }
        return false
    }

    infix fun union(other: WeeklyIntervalSet): WeeklyIntervalSet {
        if (isEmpty) return other
        if (other.isEmpty) return this
        val combined = ArrayList<MinuteInterval>(intervals.size + other.intervals.size)
        combined.addAll(intervals)
        combined.addAll(other.intervals)
        return merge(combined)
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is WeeklyIntervalSet && intervals == other.intervals)

    override fun hashCode(): Int = intervals.hashCode()

    override fun toString(): String = intervals.joinToString(", ", "[", "]") { "[${it.start},${it.end})" }

    companion object {
        val EMPTY = WeeklyIntervalSet(emptyList())

        /** Sweep-line O(n log n) merge of arbitrary intervals into a canonical disjoint non-adjacent set. */
        fun merge(raw: List<MinuteInterval>): WeeklyIntervalSet {
            if (raw.isEmpty()) return EMPTY
            val sorted = raw.sorted()
            val merged = ArrayList<MinuteInterval>(sorted.size)
            var curStart = sorted[0].start
            var curEnd = sorted[0].end
            for (i in 1 until sorted.size) {
                val next = sorted[i]
                if (next.start <= curEnd) {
                    if (next.end > curEnd) curEnd = next.end
                } else {
                    merged.add(MinuteInterval(curStart, curEnd))
                    curStart = next.start
                    curEnd = next.end
                }
            }
            merged.add(MinuteInterval(curStart, curEnd))
            return WeeklyIntervalSet(merged)
        }
    }
}

object WeeklyCoverage {
    private val ALL_DAYS = DayOfWeek.values().toSet()

    fun minuteOfDay(t: LocalTime): Int = t.hour * 60 + t.minute

    fun spanMinutes(start: LocalTime, end: LocalTime): Int {
        val d = (minuteOfDay(end) - minuteOfDay(start) + MinuteInterval.DAY_MINUTES) % MinuteInterval.DAY_MINUTES
        return if (d == 0) MinuteInterval.DAY_MINUTES else d
    }

    private fun addWrapped(out: MutableList<MinuteInterval>, startMin: Int, endMin: Int) {
        val week = MinuteInterval.WEEK_MINUTES
        val len = endMin - startMin
        if (len <= 0) return
        if (len >= week) {
            out.add(MinuteInterval(0, week))
            return
        }
        val normStart = ((startMin % week) + week) % week
        val normEnd = normStart + len
        if (normEnd <= week) {
            out.add(MinuteInterval(normStart, normEnd))
        } else {
            out.add(MinuteInterval(normStart, week))
            out.add(MinuteInterval(0, normEnd - week))
        }
    }

    fun windowIntervals(
        days: Set<DayOfWeek>,
        start: LocalTime,
        end: LocalTime,
        guardMinutes: Int = 0
    ): WeeklyIntervalSet {
        if (days.isEmpty() || start == end) return WeeklyIntervalSet.EMPTY
        val span = spanMinutes(start, end)
        val startOfDay = minuteOfDay(start)
        val lead = guardMinutes.coerceAtLeast(0)
        val raw = ArrayList<MinuteInterval>(days.size * 2)
        for (day in days) {
            val dayOffset = (day.value - 1) * MinuteInterval.DAY_MINUTES
            val s = dayOffset + startOfDay - lead
            val e = dayOffset + startOfDay + span
            addWrapped(raw, s, e)
        }
        return WeeklyIntervalSet.merge(raw)
    }

    fun dailyActive(start: LocalTime, end: LocalTime): WeeklyIntervalSet =
        windowIntervals(ALL_DAYS, start, end, guardMinutes = 0)

    fun dailyProtected(start: LocalTime, end: LocalTime, guardMinutes: Int): WeeklyIntervalSet =
        windowIntervals(ALL_DAYS, start, end, guardMinutes = guardMinutes)

    fun planActive(plan: Plan): WeeklyIntervalSet =
        if (!plan.enabled) WeeklyIntervalSet.EMPTY
        else windowIntervals(plan.days, plan.startTime, plan.endTime, guardMinutes = 0)

    /** Guard union Active: every minute where loosening/editing is blocked by this plan. */
    fun planProtected(plan: Plan): WeeklyIntervalSet =
        if (!plan.enabled) WeeklyIntervalSet.EMPTY
        else windowIntervals(plan.days, plan.startTime, plan.endTime, guardMinutes = plan.guardMinutes)

    fun unionActive(plans: Iterable<Plan>): WeeklyIntervalSet {
        val raw = ArrayList<MinuteInterval>()
        for (plan in plans) {
            if (!plan.enabled) continue
            raw.addAll(planActive(plan).intervals)
        }
        return WeeklyIntervalSet.merge(raw)
    }

    fun unionProtected(plans: Iterable<Plan>): WeeklyIntervalSet {
        val raw = ArrayList<MinuteInterval>()
        for (plan in plans) {
            if (!plan.enabled) continue
            raw.addAll(planProtected(plan).intervals)
        }
        return WeeklyIntervalSet.merge(raw)
    }
}
