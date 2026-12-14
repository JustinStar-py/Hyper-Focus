package ir.night.guard

import android.content.SharedPreferences
import android.util.AtomicFile
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.DayOfWeek
import java.time.LocalTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import org.json.JSONArray
import org.json.JSONObject

private const val KEY_SCHEMA = "schema_version"
private const val KEY_PLANS = "plans_json"
private const val KEY_PLANS_BACKUP = "plans_json_backup"
private const val KEY_PENDING = "pending_json"
private const val KEY_ALLOW_REPEATED_CALLS = "allow_repeated_calls"
private const val STATE_FILE_NAME = "policy_state.json"
private const val STATE_BACKUP_NAME = "policy_state.backup.json"
private const val ENVELOPE_SCHEMA_VERSION = 2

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
        muteMessages = o.optBoolean("mute", true)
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
    .put("repeatCalls", allowRepeatedCalls)

private fun settingsFromJson(o: JSONObject): ProtectionSettings {
    val d = ProtectionSettings()
    var start = LocalTime.parse(o.getString("hs"))
    var end = LocalTime.parse(o.getString("he"))
    if (start == end) { start = d.lockHoursStart; end = d.lockHoursEnd }
    return ProtectionSettings(
        masterEnabled = o.getBoolean("master"),
        lockHoursStart = start,
        lockHoursEnd = end,
        rejectCalls = o.getBoolean("reject"),
        muteMessages = o.getBoolean("mute"),
        allowRepeatedCalls = o.optBoolean("repeatCalls", false)
    )
}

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
                "plan" -> PendingChange.OfPlan(
                    id, deadline, planFromJson(o.getJSONObject("base")),
                    o.optJSONObject("target")?.let { planFromJson(it) }
                )
                "settings" -> PendingChange.OfSettings(
                    id, deadline,
                    settingsFromJson(o.getJSONObject("base")), settingsFromJson(o.getJSONObject("target"))
                )
                else -> null
            }
        }.getOrNull()
        if (change != null) out.add(change)
    }
    return out
}

// ------------------------------------------------------------------ CRC32 AtomicFile envelope

internal object PolicyEnvelope {
    class DecodedDocument(
        val plans: List<Plan>,
        val skippedPlans: Int,
        val settings: ProtectionSettings,
        val pending: List<PendingChange>,
        val settingsOrPendingProblems: List<String>
    )

    fun crc32Of(payload: String): Long {
        val crc = CRC32()
        crc.update(payload.toByteArray(StandardCharsets.UTF_8))
        return crc.value
    }

    fun encodeEnvelope(plansRaw: String, settings: ProtectionSettings, pendingRaw: String): ByteArray {
        val payload = JSONObject()
            .put("plans", plansRaw)
            .put("settings", settings.toJson())
            .put("pending", pendingRaw)
            .toString()
        val envelope = JSONObject()
            .put("schema", ENVELOPE_SCHEMA_VERSION)
            .put("crc32", crc32Of(payload))
            .put("payload", payload)
            .toString()
        return envelope.toByteArray(StandardCharsets.UTF_8)
    }

    fun decodeEnvelope(bytes: ByteArray): DecodedDocument {
        val root = JSONObject(String(bytes, StandardCharsets.UTF_8))
        val schema = root.getInt("schema")
        require(schema in 1..ENVELOPE_SCHEMA_VERSION) { "نسخهٔ فایل داده پشتیبانی نمی‌شود ($schema)." }
        val expectedCrc = root.getLong("crc32")
        val payloadStr = root.getString("payload")
        val actualCrc = crc32Of(payloadStr)
        require(actualCrc == expectedCrc) { "خرابی فایل داده (عدم تطابق CRC32)." }

        val payload = JSONObject(payloadStr)
        val decodedPlans = decodeAll(payload.getString("plans"))
        val minorProblems = ArrayList<String>()
        val settings = runCatching { settingsFromJson(payload.getJSONObject("settings")) }.getOrElse {
            minorProblems += "تنظیمات ذخیره‌شده خراب بود."
            ProtectionSettings()
        }
        val pending = runCatching { decodePending(payload.optString("pending", "[]")) }.getOrElse {
            minorProblems += "درخواست‌های در انتظار خوانده نشدند."
            emptyList()
        }
        return DecodedDocument(decodedPlans.plans, decodedPlans.skipped, settings, pending, minorProblems)
    }

    fun writeAtomic(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
            atomic.finishWrite(out)
        } catch (t: Throwable) {
            atomic.failWrite(out)
            throw t
        }
    }

    fun readAtomic(file: File): ByteArray? {
        if (!file.exists()) return null
        return AtomicFile(file).readFully()
    }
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
            if (selected.isNotEmpty()) add(
                Plan(
                    "legacy-apps", "برنامه‌های منتخب قبلی",
                    PlanType.APP_LOCK, enabled = false, packages = selected
                )
            )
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
                key in listOf("ever_used", "earliest_reuse", "armed", "selected", "strict_screen_lock")
            ) edit.remove(key)
        }
        check(edit.commit())
    }
}

// ------------------------------------------------------------------ repository

/**
 * Immutable point-in-time snapshot of repository data published via [AtomicReference].
 * Guarantees lock-free, tear-free reads of plans + settings + pending on the main thread.
 */
data class RepoState(
    val plans: List<Plan> = emptyList(),
    val settings: ProtectionSettings = ProtectionSettings(),
    val pending: List<PendingChange> = emptyList(),
    val loadProblem: String? = null,
    val plansProblem: String? = null
)

class PendingResult(val applied: List<PendingChange>, val dropped: List<PendingChange>)

/**
 * Never throws from the constructor. If something could not be read, [loadProblem] says what.
 * NOTE: loadProblem != null together with an empty plan list means protection is effectively off.
 *
 * Uses [AtomicFile] with CRC32 integrity verification + automatic backup restore when [storageDir]
 * is provided, while maintaining full backwards compatibility with SharedPreferences.
 */
class PlanRepository(
    private val prefs: SharedPreferences,
    private val storageDir: File? = null
) {
    private val stateFile: File? = storageDir?.let { File(it, STATE_FILE_NAME) }
    private val backupFile: File? = storageDir?.let { File(it, STATE_BACKUP_NAME) }

    private val stateRef = AtomicReference(RepoState())

    fun currentState(): RepoState = stateRef.get()

    val plans: List<Plan> get() = stateRef.get().plans
    val settings: ProtectionSettings get() = stateRef.get().settings
    val pending: List<PendingChange> get() = stateRef.get().pending
    val loadProblem: String? get() = stateRef.get().loadProblem
    val plansProblem: String? get() = stateRef.get().plansProblem

    init { load() }

    private fun load() {
        val problems = ArrayList<String>()       // settings / pending
        val planProblems = ArrayList<String>()   // only what can leave the plan list empty
        runCatching { LegacyMigration.migrate(prefs) }
            .onFailure { planProblems += "مهاجرت دادهٔ قبلی کامل نشد." }

        val primary = stateFile
        val backup = backupFile
        val hasAtomicFiles = (primary != null && primary.exists()) || (backup != null && backup.exists())

        if (hasAtomicFiles) {
            val loadedDoc = loadFromAtomicFiles(primary, backup, planProblems, problems)
            if (loadedDoc != null) {
                if (loadedDoc.skippedPlans > 0) planProblems += "${loadedDoc.skippedPlans} طرح خوانده نشد.".fa()
                problems.addAll(loadedDoc.settingsOrPendingProblems)
                publishLoaded(loadedDoc.plans, loadedDoc.settings, loadedDoc.pending, planProblems, problems)
                return
            }
            // Both atomic files were unreadable; fall back to SharedPreferences backup as last resort.
            val fallbackPlans = readPlansFromPrefs(planProblems)
            val fallbackSettings = readSettingsFromPrefs(problems)
            val fallbackPending = readPendingFromPrefs(problems)
            publishLoaded(fallbackPlans, fallbackSettings, fallbackPending, planProblems, problems)
            return
        }

        // Fresh install or first upgrade from SharedPreferences-only version.
        val loadedPlans = readPlansFromPrefs(planProblems)
        val loadedSettings = readSettingsFromPrefs(problems)
        val loadedPending = readPendingFromPrefs(problems)
        publishLoaded(loadedPlans, loadedSettings, loadedPending, planProblems, problems)

        // Seed the CRC32-protected AtomicFile if we have valid storage and existing schema data.
        if (primary != null && planProblems.isEmpty() &&
            (prefs.getInt(KEY_SCHEMA, 0) >= 1 || loadedPlans.isNotEmpty() || loadedSettings != ProtectionSettings())
        ) {
            runCatching {
                val plansRaw = encode(loadedPlans)
                val pendingRaw = JSONArray(loadedPending.map { it.toJson() }).toString()
                PolicyEnvelope.writeAtomic(primary, PolicyEnvelope.encodeEnvelope(plansRaw, loadedSettings, pendingRaw))
            }
        }
    }

    private fun loadFromAtomicFiles(
        primary: File?,
        backup: File?,
        planProblems: MutableList<String>,
        problems: MutableList<String>
    ): PolicyEnvelope.DecodedDocument? {
        if (primary != null && primary.exists()) {
            val res = runCatching {
                val bytes = PolicyEnvelope.readAtomic(primary) ?: error("فایل اصلی خالی است.")
                PolicyEnvelope.decodeEnvelope(bytes)
            }
            if (res.isSuccess) return res.getOrNull()
            planProblems += res.exceptionOrNull()?.message ?: "فایل دادهٔ طرح‌ها خراب است."
        }
        if (backup != null && backup.exists()) {
            val res = runCatching {
                val bytes = PolicyEnvelope.readAtomic(backup) ?: error("فایل پشتیبان خالی است.")
                PolicyEnvelope.decodeEnvelope(bytes)
            }
            if (res.isSuccess) {
                problems += "داده از نسخهٔ پشتیبان تأییدشده (CRC32) برگردانده شد."
                return res.getOrNull()
            }
            planProblems += "نسخهٔ پشتیبان نیز خراب است."
        }
        return null
    }

    private fun publishLoaded(
        loadedPlans: List<Plan>,
        loadedSettings: ProtectionSettings,
        loadedPending: List<PendingChange>,
        planProblems: List<String>,
        problems: List<String>
    ) {
        val pp = planProblems.takeIf { it.isNotEmpty() }?.joinToString(" ")
        val lp = (planProblems + problems).takeIf { it.isNotEmpty() }?.joinToString(" ")
        stateRef.set(RepoState(loadedPlans, loadedSettings, loadedPending, lp, pp))
    }

    private fun readPlansFromPrefs(problems: MutableList<String>): List<Plan> {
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

    private fun readSettingsFromPrefs(problems: MutableList<String>): ProtectionSettings {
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
            masterEnabled = prefs.getBoolean("master_enabled", false),
            lockHoursStart = start,
            lockHoursEnd = end,
            rejectCalls = prefs.getBoolean("reject_focus_calls", false),
            muteMessages = prefs.getBoolean("mute_focus_messages", false),
            allowRepeatedCalls = prefs.getBoolean(KEY_ALLOW_REPEATED_CALLS, false)
        )
    }

    private fun readPendingFromPrefs(problems: MutableList<String>): List<PendingChange> {
        val raw = prefs.getString(KEY_PENDING, null) ?: return emptyList()
        return runCatching { decodePending(raw) }.getOrElse {
            problems += "درخواست‌های در انتظار خوانده نشدند."
            emptyList()
        }
    }

    /**
     * The only write path: plans, settings and pending requests go into one verified atomic commit
     * (CRC32-protected AtomicFile + SharedPreferences mirror), so a crash can never leave a
     * half-applied change. In-memory state is published atomically only after persistence succeeds.
     */
    @Synchronized
    internal fun commit(
        nextPlans: List<Plan> = plans,
        nextSettings: ProtectionSettings = settings,
        nextPending: List<PendingChange> = pending
    ) {
        val prev = stateRef.get()
        require(nextSettings.lockHoursStart != nextSettings.lockHoursEnd) { PolicyMessages.SAME_START_END }
        val raw = encode(nextPlans) // also runs requireSavable() on every plan
        val verified = decodeAll(raw)
        check(verified.skipped == 0 && verified.plans == nextPlans) { "ثبت طرح‌ها تأیید نشد." }
        val pendingRaw = JSONArray(nextPending.map { it.toJson() }).toString()

        val primary = stateFile
        val backup = backupFile
        if (primary != null) {
            val envelopeBytes = PolicyEnvelope.encodeEnvelope(raw, nextSettings, pendingRaw)
            // Verify round-trip checksum & decode before touching disk.
            val checkDoc = PolicyEnvelope.decodeEnvelope(envelopeBytes)
            check(checkDoc.skippedPlans == 0 && checkDoc.plans == nextPlans) { "تأیید بستهٔ CRC32 ناموفق بود." }
            if (backup != null && nextPlans != prev.plans && primary.exists()) {
                runCatching {
                    val prevBytes = PolicyEnvelope.readAtomic(primary)
                    if (prevBytes != null && runCatching { PolicyEnvelope.decodeEnvelope(prevBytes) }.isSuccess) {
                        PolicyEnvelope.writeAtomic(backup, prevBytes)
                    }
                }
            }
            PolicyEnvelope.writeAtomic(primary, envelopeBytes)
        }

        val edit = prefs.edit()
        if (nextPlans != prev.plans) prefs.getString(KEY_PLANS, null)?.let { edit.putString(KEY_PLANS_BACKUP, it) }
        edit.putInt(KEY_SCHEMA, ENVELOPE_SCHEMA_VERSION)
            .putString(KEY_PLANS, raw)
            .putBoolean("master_enabled", nextSettings.masterEnabled)
            .putString("hours_start", nextSettings.lockHoursStart.toString())
            .putString("hours_end", nextSettings.lockHoursEnd.toString())
            .putBoolean("reject_focus_calls", nextSettings.rejectCalls)
            .putBoolean("mute_focus_messages", nextSettings.muteMessages)
            .putBoolean(KEY_ALLOW_REPEATED_CALLS, nextSettings.allowRepeatedCalls)
            .putString(KEY_PENDING, pendingRaw)
        check(edit.commit()) { "ذخیره‌سازی انجام نشد." }

        val nextPlansProblem = if (nextPlans != prev.plans) null else prev.plansProblem
        val nextLoadProblem = if (nextPlansProblem == null && prev.plansProblem != null) null else prev.loadProblem
        stateRef.set(RepoState(nextPlans, nextSettings, nextPending, nextLoadProblem, nextPlansProblem))
    }

    internal fun save(next: List<Plan>) = commit(nextPlans = next)

    internal fun save(next: ProtectionSettings) = commit(nextSettings = next)

    // ---- delayed (loosening) changes

    /** [target] == null requests deletion. One request per plan. */
    @Synchronized
    internal fun requestPlanChange(base: Plan, target: Plan?, clock: DelayClock): PendingChange {
        check(pending.none { it is PendingChange.OfPlan && it.base.id == base.id }) {
            PolicyMessages.PENDING_PLAN_EXISTS
        }
        target?.requireSavable()
        val change = PendingChange.OfPlan(
            UUID.randomUUID().toString(),
            DelayDeadline.start(clock, LOOSENING_DELAY_MS), base, target
        )
        commit(nextPending = pending + change)
        return change
    }

    @Synchronized
    internal fun requestSettingsChange(base: ProtectionSettings, target: ProtectionSettings, clock: DelayClock): PendingChange {
        pending.firstOrNull { it is PendingChange.OfSettings && it.base == base && it.target == target }
            ?.let { return it } // identical request already waiting
        val change = PendingChange.OfSettings(
            UUID.randomUUID().toString(),
            DelayDeadline.start(clock, LOOSENING_DELAY_MS), base, target
        )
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
