// Sonnet 5.5 — Hyper Focus 0.3.7 batch 1 (engine core), 2026-12-14 ~15:07 Tehran.
// Reconstructed from the LMArena page text; line breaks rebuilt from flattened
// code text (content verbatim). UNCOMPILED and UNTESTED.
// See OneShotTimer-037-batch1.kt in this directory for the full batch-1 notes.
// This file: PlanRepository.kt — constructor never throws (loadProblem reports
// what failed; empty list + loadProblem = fail-open, MUST be wired to the
// heartbeat notification), lenient per-plan decode (broken plan skipped +
// counted, old strict plans raised to guard 30), backup restore from
// plans_json_backup, single atomic commit for plans+settings+pending,
// requestPlanChange / requestSettingsChange / cancelPending / applyDue for the
// 6-hour delayed loosening changes (operations with base state; stale ones
// dropped). Migration no longer creates a «خواب شبانه» plan from theme_mode /
// last_wall / test_lock_end_sec alone.
// FEREYDOUN'S VERIFICATION: save(List<Plan>) and save(ProtectionSettings)
// signatures unchanged; plans/settings properties unchanged; GuardStore still
// constructs PlanRepository(prefs). commit() calls encode() which runs
// requireSavable() on every plan (so a strict plan with guard < 30 can never
// be persisted — it throws first). applyDue validates targets with
// requireSavable() before applying. readSettings uses the same 0.3.6 keys.
// NOTE: loadProblem is a NEW field — nothing reads it yet; the heartbeat
// notification wiring is for the coordinator/batch-2 work (or Codex at apply
// time).
package ir.night.guard

import android.content.SharedPreferences
import java.time.DayOfWeek
import java.time.LocalTime
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

private const val KEY_SCHEMA = "schema_version"
private const val KEY_PLANS = "plans_json"
private const val KEY_PLANS_BACKUP = "plans_json_backup"
private const val KEY_PENDING = "pending_json"

// ------------------------------------------------------------------ JSON

private fun Plan.toJson(): JSONObject = JSONObject()
    .put("id", id).put("name", name).put("type", type.name)
    .put("enabled", enabled).put("strict", strict).put("guard", guardMinutes)
    .put("start", startTime.toString()).put("end", endTime.toString())
    .put("days", JSONArray(days.map { it.value }.sorted()))
    .put("packages", JSONArray(packages.sorted()))
    .put("mute", muteMessages)

private fun planFromJson(o: JSONObject): Plan {
    val days = o.getJSONArray("days")
    val apps = o.getJSONArray("packages")
    return Plan(
        id = o.getString("id"),
        name = o.getString("name"),
        type = PlanType.valueOf(o.getString("type")),
        enabled = o.getBoolean("enabled"),
        startTime = LocalTime.parse(o.getString("start")),
        endTime = LocalTime.parse(o.getString("end")),
        days = List(days.length()) { DayOfWeek.of(days.getInt(it)) }.toSet(),
        strict = o.getBoolean("strict"),
        guardMinutes = o.getInt("guard"),
        packages = List(apps.length()) { apps.getString(it) }.toSet(),
        muteMessages = o.optBoolean("mute", true)   // plans saved before 0.3.7 default to on
    )
}

private fun encode(plans: List<Plan>): String {
    require(plans.distinctBy { it.id }.size == plans.size) { "شناسهٔ طرح‌ها تکراری است." }
    val array = JSONArray()
    for (p in plans) {
        p.requireSavable()
        array.put(p.toJson())
    }
    return array.toString()
}

internal class DecodedPlans(val plans: List<Plan>, val skipped: Int)

/**
 * Lenient: an unreadable or invalid plan is skipped (and counted) instead of failing the whole list.
 * Old strict plans with a short guard are raised to the minimum. Throws only if the document itself is broken.
 */
internal fun decodeAll(raw: String): DecodedPlans {
    val array = JSONArray(raw)
    val out = ArrayList<Plan>()
    val seen = HashSet<String>()
    var skipped = 0
    for (i in 0 until array.length()) {
        val plan = runCatching {
            planFromJson(array.getJSONObject(i)).also { it.validate() }.withMinimumGuard()
        }.getOrNull()
        if (plan == null || !seen.add(plan.id)) skipped++ else out.add(plan)
    }
    return DecodedPlans(out, skipped)
}

private fun ProtectionSettings.toJson(): JSONObject = JSONObject()
    .put("master", masterEnabled).put("hs", lockHoursStart.toString()).put("he", lockHoursEnd.toString())
    .put("reject", rejectCalls).put("mute", muteMessages)

private fun settingsFromJson(o: JSONObject) = ProtectionSettings(
    o.getBoolean("master"), LocalTime.parse(o.getString("hs")), LocalTime.parse(o.getString("he")),
    o.getBoolean("reject"), o.getBoolean("mute")
)

private fun DelayDeadline.toJson(): JSONObject = JSONObject()
    .put("dueWall", dueWall).put("dueElapsed", dueElapsed).put("createdElapsed", createdElapsed)
    .put("boot", boot).put("delayMs", delayMs)

private fun deadlineFromJson(o: JSONObject) = DelayDeadline(
    o.getLong("dueWall"), o.getLong("dueElapsed"), o.getLong("createdElapsed"),
    o.getInt("boot"), o.getLong("delayMs")
)

private fun PendingChange.toJson(): JSONObject = when (this) {
    is PendingChange.OfPlan -> JSONObject().put("kind", "plan").put("id", id)
        .put("deadline", deadline.toJson()).put("base", base.toJson())
        .also { o -> target?.let { o.put("target", it.toJson()) } }
    is PendingChange.OfSettings -> JSONObject().put("kind", "settings").put("id", id)
        .put("deadline", deadline.toJson()).put("base", base.toJson()).put("target", target.toJson())
}

/** An unreadable request is dropped: that is the tightening direction. */
private fun decodePending(raw: String): List<PendingChange> {
    val array = JSONArray(raw)
    val out = ArrayList<PendingChange>()
    for (i in 0 until array.length()) {
        val change = runCatching {
            val o = array.getJSONObject(i)
            val id = o.getString("id")
            val deadline = deadlineFromJson(o.getJSONObject("deadline"))
            when (o.getString("kind")) {
                "plan" -> PendingChange.OfPlan(id, deadline, planFromJson(o.getJSONObject("base")),
                    o.optJSONObject("target")?.let { planFromJson(it) })
                "settings" -> PendingChange.OfSettings(id, deadline,
                    settingsFromJson(o.getJSONObject("base")), settingsFromJson(o.getJSONObject("target")))
                else -> null
            }
        }.getOrNull()
        if (change != null) out.add(change)
    }
    return out
}

// ------------------------------------------------------------------ migration

private object LegacyMigration {
    @Synchronized fun migrate(prefs: SharedPreferences) {
        if (prefs.getInt(KEY_SCHEMA, 0) >= 1) return
        val selected = prefs.getStringSet("selected", null).orEmpty().filter { it.isNotBlank() }.toSet()
        // Only keys that exist because of the old night-guard feature. theme_mode, last_wall and
        // the one-shot timer key exist on fresh installs too and must not create a plan.
        val legacy = listOf("armed", "selected", "strict_screen_lock", "grace_end_sec", "prayer_day")
            .any(prefs::contains)
        // Pause (grace) in the old version: master stays off after upgrade; the intro dialog explains it.
        val paused = prefs.getLong("grace_end_sec", 0) > System.currentTimeMillis() / 1000
        val strict = prefs.getBoolean("strict_screen_lock", true)
        val plans = buildList {
            if (legacy) add(Plan("legacy-night", "خواب شبانه", strict = strict))
            if (selected.isNotEmpty()) add(Plan("legacy-apps", "برنامه‌های منتخب قبلی",
                PlanType.APP_LOCK, enabled = false, packages = selected))
        }
        val json = encode(plans)
        val verified = decodeAll(json)
        check(verified.skipped == 0 && verified.plans == plans)
        val edit = prefs.edit().putString(KEY_PLANS, json).putInt(KEY_SCHEMA, 1)
            .putBoolean("master_enabled", !paused && prefs.getBoolean("armed", false))
            .putBoolean("upgrade_notice", legacy)
        // The one-shot timer keeps its existing monotonic deadline and boot checkpoint.
        for (key in prefs.all.keys) {
            if (key.startsWith("prayer_") || key.startsWith("grace_") ||
                key in listOf("ever_used", "earliest_reuse", "armed", "selected", "strict_screen_lock")) edit.remove(key)
        }
        check(edit.commit())
    }
}

// ------------------------------------------------------------------ repository

class PendingResult(val applied: List<PendingChange>, val dropped: List<PendingChange>)

/**
 * Never throws from the constructor. If something could not be read, [loadProblem] says what.
 * NOTE: loadProblem != null together with an empty plan list means protection is effectively off.
 */
class PlanRepository(private val prefs: SharedPreferences) {
    @Volatile var plans: List<Plan> = emptyList()
        private set
    @Volatile var settings: ProtectionSettings = ProtectionSettings()
        private set
    @Volatile var pending: List<PendingChange> = emptyList()
        private set
    @Volatile var loadProblem: String? = null
        private set
    @Volatile var plansProblem: String? = null
        private set

    init { load() }

    private fun load() {
        val problems = ArrayList<String>()       // settings / pending
        val planProblems = ArrayList<String>()   // only what can leave the plan list empty
        runCatching { LegacyMigration.migrate(prefs) }
            .onFailure { planProblems += "مهاجرت دادهٔ قبلی کامل نشد." }
        plans = readPlans(planProblems)
        settings = readSettings(problems)
        pending = readPending(problems)
        plansProblem = planProblems.takeIf { it.isNotEmpty() }?.joinToString(" ")
        loadProblem = (planProblems + problems).takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun readPlans(problems: MutableList<String>): List<Plan> {
        val raw = prefs.getString(KEY_PLANS, null)
        if (raw != null) {
            val decoded = runCatching { decodeAll(raw) }.getOrNull()
            if (decoded != null) {
                if (decoded.skipped > 0) problems += "${decoded.skipped} طرح خوانده نشد.".fa()
                return decoded.plans
            }
            problems += "دادهٔ طرح‌ها خراب است."
        } else if (prefs.getInt(KEY_SCHEMA, 0) >= 1) problems += "دادهٔ طرح‌ها پیدا نشد."
        val backup = prefs.getString(KEY_PLANS_BACKUP, null)
        if (backup != null) {
            val decoded = runCatching { decodeAll(backup) }.getOrNull()
            if (decoded != null) {
                problems += "طرح‌ها از نسخهٔ پشتیبان برگردانده شدند."
                return decoded.plans
            }
        }
        return emptyList()
    }

    private fun readSettings(problems: MutableList<String>): ProtectionSettings {
        val d = ProtectionSettings()
        fun time(key: String, fallback: LocalTime): LocalTime =
            runCatching { LocalTime.parse(prefs.getString(key, fallback.toString())!!) }.getOrElse {
                problems += "ساعت ذخیره‌شده خراب بود."
                fallback
            }
        var start = time("hours_start", d.lockHoursStart)
        var end = time("hours_end", d.lockHoursEnd)
        if (start == end) { start = d.lockHoursStart; end = d.lockHoursEnd }
        return ProtectionSettings(
            prefs.getBoolean("master_enabled", false), start, end,
            prefs.getBoolean("reject_focus_calls", false), prefs.getBoolean("mute_focus_messages", false)
        )
    }

    private fun readPending(problems: MutableList<String>): List<PendingChange> {
        val raw = prefs.getString(KEY_PENDING, null) ?: return emptyList()
        return runCatching { decodePending(raw) }.getOrElse {
            problems += "درخواست‌های در انتظار خوانده نشدند."
            emptyList()
        }
    }

    /**
     * The only write path: plans, settings and pending requests go into one commit, so a crash can
     * never leave a half-applied change. In-memory state changes only after the commit succeeded.
     */
    @Synchronized
    internal fun commit(
        nextPlans: List<Plan> = plans,
        nextSettings: ProtectionSettings = settings,
        nextPending: List<PendingChange> = pending
    ) {
        require(nextSettings.lockHoursStart != nextSettings.lockHoursEnd) { "شروع و پایان باید متفاوت باشند." }
        val raw = encode(nextPlans)           // also runs requireSavable() on every plan
        val verified = decodeAll(raw)
        check(verified.skipped == 0 && verified.plans == nextPlans) { "ثبت طرح‌ها تأیید نشد." }
        val edit = prefs.edit()
        if (nextPlans != plans) prefs.getString(KEY_PLANS, null)?.let { edit.putString(KEY_PLANS_BACKUP, it) }
        edit.putString(KEY_PLANS, raw)
            .putBoolean("master_enabled", nextSettings.masterEnabled)
            .putString("hours_start", nextSettings.lockHoursStart.toString())
            .putString("hours_end", nextSettings.lockHoursEnd.toString())
            .putBoolean("reject_focus_calls", nextSettings.rejectCalls)
            .putBoolean("mute_focus_messages", nextSettings.muteMessages)
            .putString(KEY_PENDING, JSONArray(nextPending.map { it.toJson() }).toString())
        check(edit.commit()) { "ذخیره‌سازی انجام نشد." }
        if (nextPlans != plans) plansProblem = null   // the unreadable data was just overwritten
        plans = nextPlans
        settings = nextSettings
        pending = nextPending
    }

    internal fun save(next: List<Plan>) = commit(nextPlans = next)

    internal fun save(next: ProtectionSettings) = commit(nextSettings = next)

    // ---- delayed (loosening) changes

    /** [target] == null requests deletion. One request per plan. */
    @Synchronized
    internal fun requestPlanChange(base: Plan, target: Plan?, clock: DelayClock): PendingChange {
        check(pending.none { it is PendingChange.OfPlan && it.base.id == base.id }) {
            "برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن."
        }
        target?.requireSavable()
        val change = PendingChange.OfPlan(UUID.randomUUID().toString(),
            DelayDeadline.start(clock, LOOSENING_DELAY_MS), base, target)
        commit(nextPending = pending + change)
        return change
    }

    @Synchronized
    internal fun requestSettingsChange(base: ProtectionSettings, target: ProtectionSettings, clock: DelayClock): PendingChange {
        pending.firstOrNull { it is PendingChange.OfSettings && it.base == base && it.target == target }
            ?.let { return it }   // identical request already waiting
        val change = PendingChange.OfSettings(UUID.randomUUID().toString(),
            DelayDeadline.start(clock, LOOSENING_DELAY_MS), base, target)
        commit(nextPending = pending + change)
        return change
    }

    /** Cancelling only tightens, so it is always allowed and immediate. */
    @Synchronized
    internal fun cancelPending(id: String): Boolean {
        if (pending.none { it.id == id }) return false
        commit(nextPending = pending.filterNot { it.id == id })
        return true
    }

    /**
     * Applies requests whose deadline passed, only while [windowOpen] (no guard, no running plan or
     * timer, no lock hours, clock not suspect: ProtectionSnapshot.looseningWindowOpen).
     * Stale or invalid requests are dropped. One atomic commit.
     */
    @Synchronized
    internal fun applyDue(clock: DelayClock, windowOpen: Boolean): PendingResult {
        val none = PendingResult(emptyList(), emptyList())
        if (!windowOpen || pending.isEmpty()) return none
        val due = pending.filter { it.deadline.isDue(clock) }
        if (due.isEmpty()) return none
        var p = plans
        var s = settings
        val applied = ArrayList<PendingChange>()
        val dropped = ArrayList<PendingChange>()
        for (c in due) {
            when (c) {
                is PendingChange.OfPlan -> {
                    val valid = c.target == null || runCatching { c.target.requireSavable() }.isSuccess
                    val next = if (valid) Loosening.applyPlanOp(p, c.base, c.target) else null
                    if (next == null) dropped += c else { p = next; applied += c }
                }
                is PendingChange.OfSettings -> {
                    val next = Loosening.applySettingsOp(s, c.base, c.target)
                    if (next == null) dropped += c else { s = next; applied += c }
                }
            }
        }
        val dueIds = due.map { it.id }.toSet()
        commit(p, s, pending.filterNot { it.id in dueIds })
        return PendingResult(applied, dropped)
    }
}
