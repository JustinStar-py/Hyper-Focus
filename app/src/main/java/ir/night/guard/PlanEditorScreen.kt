// Hyper Focus 0.3.7 — PlanEditorScreen.kt (UI batch, part 2/5). UNCOMPILED.
// Full-screen plan editor. Draft lives in MainActivity.editorDraft (not in widgets).
//  - Structural edits (switches, chips, times, type, days) -> draft.refresh -> render(), and the
//    TalkBack focus is put back on the same control (focusTag).
//  - Typing (name, guard) -> draft.light only repaints dependent lines, so keyboard/focus stay.
//  - Save closes the editor ONLY on success (change(onDone)); delete too. Failure keeps the draft.
//  - Rotation: EditorDraft.writeTo(Bundle) / MainActivity.restoreDraft(Bundle) (no Parcelable).
//  - 0.3.7: strict => guard >= STRICT_MIN_GUARD_MINUTES (UI never offers less, toggling strict raises it),
//    per-plan mute switch, pending-request banner, ChangeNote for PARTIAL, delete via confirmDanger.
// Also defines cardTitle() and section() (do NOT add them again in UiKit).
package ir.night.guard

import android.app.TimePickerDialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.util.UUID

/** Same wording as PolicyCoordinator's exception, so UI and engine agree. */
const val PENDING_PLAN_MESSAGE = "برای این طرح یک درخواست در انتظار هست. اول آن را لغو کن."

/**
 * strict on an APP_LOCK plan counts as "strict plan enabled" (Settings/installer always closed),
 * although display() does not lock the screen for it. The UI says so honestly (strictSubtitle).
 */
private const val STRICT_ON_APP_LOCK = true

// ───────────────────────── small shared helpers ─────────────────────────

fun MainActivity.cardTitle(value: String, size: Int = 20): TextView = heading(value, size)

/** Section title (TalkBack heading) + divider. Returns a view; add it with body.addView. */
fun MainActivity.section(value: String): LinearLayout = column().apply {
    setPadding(0, dp(12), 0, dp(4))
    addView(heading(value, 20))
    addDivider()
}

/** "حذف طرح" for a pending delete, otherwise "تغییر طرح". Reusable by the home screen (part 3). */
fun planPendingWhat(p: PendingChange): String =
    if (p is PendingChange.OfPlan && p.target == null) "حذف طرح" else "تغییر طرح"

/** Pending status + immediate cancel button for a plan's request. Reusable by the home screen. */
fun MainActivity.planPendingLine(s: ProtectionSnapshot, p: PendingChange): LinearLayout =
    pendingLine(pendingStatusText(planPendingWhat(p), s)) { cancelRequest(p) }

fun MainActivity.pickTime(time: LocalTime, done: (LocalTime) -> Unit) {
    TimePickerDialog(this, { _, h, m -> done(LocalTime.of(h, m)) }, time.hour, time.minute, true).show()
}

fun EditText.watch(update: () -> Unit) {
    addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) = update()
    })
}

// ───────────────────────── draft ─────────────────────────

class EditorDraft(
    val id: String,
    val original: Plan?,
    var name: String,
    var enabled: Boolean,
    var type: PlanType,
    var start: LocalTime,
    var end: LocalTime,
    var strict: Boolean,
    var mute: Boolean,
    var guardText: String,
    var days: Set<DayOfWeek>,
    var apps: Set<String>
) {
    /** True after the first failed save; only then are problems listed. */
    var attempted = false

    /** Set by MainActivity.render(): rebuild the whole editor page. */
    var refresh: (() -> Unit)? = null

    /** Set by editorPage(): repaint only the lines that depend on typed text. */
    var light: (() -> Unit)? = null

    /** Tag of the control that should get TalkBack focus after the next rebuild. */
    var focusTag: String? = null

    val effectiveStrict: Boolean get() = strict && (type == PlanType.PHONE_LOCK || STRICT_ON_APP_LOCK)

    private val base: Plan get() = original ?: Plan(id, "")

    fun toPlan(): Plan = base.copy(
        name = name.trim(),
        enabled = enabled,
        type = type,
        startTime = start,
        endTime = end,
        strict = effectiveStrict,
        muteMessages = mute,
        guardMinutes = (guardText.toIntOrNull() ?: 0).coerceIn(0, 120),
        days = days.toSet(),
        packages = if (type == PlanType.APP_LOCK) apps else emptySet()
    )

    /** The draft as it was when the editor opened; dirty = differs from this. */
    val initial: Plan = toPlan()

    fun isDirty(): Boolean = toPlan() != initial

    /** Turning strict on never leaves an invalid guard behind. */
    fun raiseGuardForStrict() {
        val g = guardText.toIntOrNull()
        if (g == null || g < STRICT_MIN_GUARD_MINUTES) guardText = STRICT_MIN_GUARD_MINUTES.toString().fa()
    }

    fun issues(): List<String> {
        val list = mutableListOf<String>()
        if (name.isBlank()) list.add("نام طرح را وارد کن.")
        if (days.isEmpty()) list.add("حداقل یک روز را انتخاب کن.")
        if (type == PlanType.APP_LOCK && apps.isEmpty()) list.add("حداقل یک برنامه انتخاب کن.")
        val g = guardText.toIntOrNull()
        if (g == null || g !in 0..120) list.add("گارد بین ۰ و ۱۲۰ دقیقه است.")
        else if (effectiveStrict && g < STRICT_MIN_GUARD_MINUTES)
            list.add("برای طرح سخت‌گیر گارد حداقل $STRICT_MIN_GUARD_MINUTES دقیقه است.".fa())
        return list
    }

    companion object {
        fun fresh(original: Plan?, id: String? = null) = EditorDraft(
            id = original?.id ?: id ?: UUID.randomUUID().toString(),
            original = original,
            name = original?.name ?: "",
            enabled = original?.enabled ?: true,
            type = original?.type ?: PlanType.PHONE_LOCK,
            start = original?.startTime ?: LocalTime.of(23, 0),
            end = original?.endTime ?: LocalTime.of(5, 0),
            strict = original?.strict ?: false,
            mute = original?.muteMessages ?: true,
            guardText = (original?.guardMinutes ?: 30).toString().fa(),
            days = original?.days ?: week.toSet(),
            apps = original?.packages ?: emptySet()
        )
    }
}

// ───────────────────────── rotation: manual save / restore ─────────────────────────

fun EditorDraft.writeTo(b: Bundle) {
    b.putBoolean("ed_open", true)
    b.putString("ed_id", id)
    b.putString("ed_orig", original?.id)
    b.putString("ed_name", name)
    b.putBoolean("ed_enabled", enabled)
    b.putString("ed_type", type.name)
    b.putString("ed_start", start.toString())
    b.putString("ed_end", end.toString())
    b.putBoolean("ed_strict", strict)
    b.putBoolean("ed_mute", mute)
    b.putString("ed_guard", guardText)
    b.putStringArrayList("ed_days", ArrayList(days.map { it.name }))
    b.putStringArrayList("ed_apps", ArrayList(apps))
    b.putBoolean("ed_attempted", attempted)
}

/**
 * Null = nothing to restore, or the plan it referred to is gone / was already saved
 * (a save that finished while the activity was being recreated).
 */
fun MainActivity.restoreDraft(b: Bundle): EditorDraft? {
    if (!b.getBoolean("ed_open", false)) return null
    val id = b.getString("ed_id") ?: return null
    val originalId = b.getString("ed_orig")
    val plans = controller.plans
    val original: Plan? = if (originalId != null) {
        plans.firstOrNull { it.id == originalId } ?: return null
    } else {
        if (plans.any { it.id == id }) return null
        null
    }
    return try {
        EditorDraft.fresh(original, id).also { d ->
            d.name = b.getString("ed_name") ?: d.name
            d.enabled = b.getBoolean("ed_enabled", d.enabled)
            d.type = b.getString("ed_type")?.let { PlanType.valueOf(it) } ?: d.type
            d.start = b.getString("ed_start")?.let { LocalTime.parse(it) } ?: d.start
            d.end = b.getString("ed_end")?.let { LocalTime.parse(it) } ?: d.end
            d.strict = b.getBoolean("ed_strict", d.strict)
            d.mute = b.getBoolean("ed_mute", d.mute)
            d.guardText = b.getString("ed_guard") ?: d.guardText
            b.getStringArrayList("ed_days")?.let { list ->
                d.days = list.mapNotNull { runCatching { DayOfWeek.valueOf(it) }.getOrNull() }.toSet()
            }
            b.getStringArrayList("ed_apps")?.let { d.apps = it.toSet() }
            d.attempted = b.getBoolean("ed_attempted", false)
        }
    } catch (e: RuntimeException) {
        null
    }
}

// ───────────────────────── save preview ─────────────────────────

/**
 * PARTIAL for a plan: the real split is decided by Loosening in the coordinator, so this text is
 * deliberately general. If Loosening can describe the split, build the note from it instead.
 */
private val planPartialNote = ChangeNote(
    applied = "بخش سخت‌گیرانهٔ تغییرات این طرح.",
    waiting = "بخش شل‌کننده (مثل خاموش‌کردن طرح یا سخت‌گیری، کم‌کردن روز یا برنامه، کوتاه‌کردن اجرا یا گارد)."
)

/**
 * Shows the confirmation dialog ONLY. [onSaved] runs after savePlan has SUCCEEDED
 * (APPLIED, REQUESTED or PARTIAL) — never on confirm, never on failure.
 */
fun MainActivity.savePreview(plan: Plan, original: Plan?, onSaved: () -> Unit = {}) {
    try {
        plan.requireSavable()
    } catch (e: IllegalArgumentException) {
        alert(e.message.orEmpty())
        return
    }
    val s = controller.snapshot()
    val preview = PlanEngine.evaluate(listOf(plan), s.settings, s.now)
    val details = when {
        !plan.enabled -> "طرح خاموش می‌ماند."
        !s.settings.masterEnabled -> "تا روشن کردن محافظت کلی اجرا نمی‌شود."
        else -> preview.preview()
    }
    val effect = when {
        plan.type == PlanType.APP_LOCK -> "فقط برنامه‌های انتخابی محدود می‌شوند."
        plan.strict -> "هنگام اجرا نمایشگر به‌طور خودکار قفل می‌شود."
        else -> "صفحهٔ تمرکز روی برنامه‌ها قرار می‌گیرد."
    }
    val mute = when {
        !plan.muteMessages -> "پیام‌ها بی‌صدا نمی‌شوند."
        !s.settings.muteMessages -> "بی‌صداکردن پیام‌ها: سوییچ کلی خاموش است."
        else -> "پیام‌ها هنگام اجرا بی‌صدا می‌شوند."
    }
    confirm("${plan.name}\n${plan.summary()}\n${plan.startTime} تا ${plan.endTime}\n$effect\n$mute\n$details\nثبت شود؟".fa()) {
        change(note = planPartialNote, onDone = { onSaved() }) {
            controller.savePlan(plan, original)
        }
    }
}

// ───────────────────────── the page ─────────────────────────

fun MainActivity.editorPage(s: ProtectionSnapshot, draft: EditorDraft) {
    val original = draft.original
    val pending = original?.let { s.pendingFor(it.id) }
    val strictEnabled = s.strictEnabled
    val lockReason = s.changeLockReason()
    val restoreFocus = draft.focusTag
    draft.focusTag = null

    fun redraw(key: String) {
        draft.focusTag = key
        draft.refresh?.invoke()
    }

    body.addView(cardTitle(if (original == null) "طرح جدید" else "ویرایش طرح", 24))
    if (original == null) {
        body.addView(label("طرح جدید؛ تا وقتی ذخیره نشده، هیچ محدودیتی اعمال نمی‌شود."))
    } else if (strictEnabled) {
        body.addView(hint("اگر تغییری حفاظت را شل کند (مثل خاموش‌کردن طرح یا سخت‌گیری)، ذخیره‌اش درخواست ثبت می‌کند و بعد از $LOOSENING_DELAY_HOURS ساعت و در اولین فرصت خارج از گارد یا اجرا اعمال می‌شود.".fa()))
    }

    if (pending != null) {
        accentCard(palette.guard) {
            addView(label("این طرح یک درخواست در انتظار دارد؛ تا لغو یا اعمال آن، ویرایش یا حذف طرح ممکن نیست.", 16))
            addView(planPendingLine(s, pending))
        }
    }

    // Problems after the first failed save (live region; rebuilt only when the list changes).
    val errorBox = column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    body.addView(errorBox)
    var shownIssues: List<String>? = null
    fun paintErrors() {
        val list = if (draft.attempted) draft.issues() else emptyList()
        if (list == shownIssues) return
        shownIssues = list
        errorBox.removeAllViews()
        list.forEach { errorBox.addView(label("• $it", 16, palette.danger)) }
    }

    // ── name & status
    body.addView(section("نام و وضعیت"))
    body.addView(field("نام طرح", draft.name).apply {
        watch { draft.name = text.toString(); draft.light?.invoke() }
    })
    body.addView(
        switchRow("طرح روشن", "وقتی خاموش است، در هیچ ساعتی اجرا نمی‌شود.", draft.enabled, true, null) {
            draft.enabled = !draft.enabled
            redraw("enabled")
        }.tagged("enabled")
    )
    body.addView(
        switchRow("سخت‌گیر هنگام اجرا", strictSubtitle(draft), draft.strict, true, null) {
            draft.strict = !draft.strict
            if (draft.strict) draft.raiseGuardForStrict()
            redraw("strict")
        }.tagged("strict")
    )
    if (draft.effectiveStrict && draft.enabled) {
        body.addView(label("با طرح روشن و محافظت کلی روشن، تنظیمات سیستم و نصب‌کننده همیشه بسته‌اند — نه فقط هنگام اجرا.", tint = palette.guard))
    }
    val muteSubtitle = "فقط وقتی همین طرح در حال اجراست اثر دارد، نه در گارد؛ به سخت‌گیر بودن وابسته نیست." +
        if (!s.settings.muteMessages) " سوییچ کلی بی‌صدا کردن پیام‌ها در تنظیمات خاموش است؛ تا روشن‌شدنش این گزینه اثری ندارد." else ""
    body.addView(
        switchRow("بی‌صدا کردن پیام‌ها در زمان اجرا", muteSubtitle, draft.mute, lockReason == null, lockReason) {
            draft.mute = !draft.mute
            redraw("mute")
        }.tagged("mute")
    )

    // ── lock type
    body.addView(section("نوع قفل"))
    body.addView(
        typeCard("قفل گوشی", "وقتی اجرا شد، نمایشگر قفل می‌شود.", draft.type == PlanType.PHONE_LOCK) {
            if (draft.type != PlanType.PHONE_LOCK) { draft.type = PlanType.PHONE_LOCK; redraw("type_phone") }
        }.tagged("type_phone"),
        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
    )
    body.addView(
        typeCard("قفل برنامه‌ها", "فقط برنامه‌های انتخابی محدود می‌شوند.", draft.type == PlanType.APP_LOCK) {
            if (draft.type != PlanType.APP_LOCK) { draft.type = PlanType.APP_LOCK; redraw("type_app") }
        }.tagged("type_app"),
        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
    )
    if (draft.type == PlanType.APP_LOCK) {
        body.addView(action("انتخاب برنامه‌ها · ${draft.apps.size}".fa()) {
            appPicker(draft.apps) { draft.apps = it; redraw("apps") }
        }.tagged("apps"))
        if (draft.apps.isNotEmpty()) body.addView(label(appNames(draft.apps), tint = palette.subtle))
    }

    // ── run time
    body.addView(section("زمان اجرا"))
    body.addView(hint("زمان‌ها به وقت تهران هستند."))
    body.addView(row().apply {
        addView(
            timeBox("شروع", draft.start) { pickTime(draft.start) { draft.start = it; redraw("start") } }.tagged("start"),
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
        )
        addView(
            timeBox("پایان", draft.end) { pickTime(draft.end) { draft.end = it; redraw("end") } }.tagged("end"),
            LinearLayout.LayoutParams(0, -2, 1f)
        )
    })
    val minutes = Duration.between(draft.start, draft.end).toMinutes().let { if (it <= 0) it + 24 * 60 else it }
    body.addView(hint(("مدت: ${minutes / 60} ساعت و ${minutes % 60} دقیقه" +
        if (draft.end <= draft.start) " · پایان در روز بعد" else "").fa()))

    // ── days
    body.addView(section("روزهای شروع طرح"))
    body.addView(row().apply {
        listOf(
            "هر روز" to week.toSet(),
            "شنبه تا چهارشنبه" to week.subList(0, 5).toSet(),
            "پنجشنبه و جمعه" to week.subList(5, 7).toSet()
        ).forEachIndexed { i, (title, set) ->
            addView(
                action2(title) { draft.days = set; redraw("days_$i") }.tagged("days_$i"),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(3); marginEnd = dp(3) }
            )
        }
    })
    body.addView(dayGrid(draft) { redraw(it) })

    // ── guard
    body.addView(section("گارد"))
    val presets = if (draft.effectiveStrict) listOf(30, 60, 120) else listOf(0, 15, 30, 60, 120)
    val presetChips = mutableListOf<Pair<Button, Int>>()
    body.addView(row().apply {
        for (n in presets) {
            val b = pickChip(n.toString().fa(), draft.guardText.toIntOrNull() == n, "$n دقیقه".fa()) {
                draft.guardText = n.toString().fa()
                redraw("guard_$n")
            }.tagged("guard_$n")
            presetChips.add(b to n)
            addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
    })
    body.addView(field("گارد به دقیقه", draft.guardText, true).apply {
        watch { draft.guardText = text.toString(); draft.light?.invoke() }
    })
    if (draft.effectiveStrict) {
        body.addView(hint("گارد طرح سخت‌گیر حداقل $STRICT_MIN_GUARD_MINUTES دقیقه است.".fa()))
    }
    val guardView = label("", 14, palette.guard)
    body.addView(guardView)

    fun paintGuard() {
        val (text, valid) = guardLineText(draft)
        guardView.text = text
        guardView.setTextColor(if (valid) palette.guard else palette.danger)
        presetChips.forEach { (b, n) ->
            stylePick(b, n.toString().fa(), draft.guardText.toIntOrNull() == n, "$n دقیقه".fa())
        }
    }

    draft.light = {
        paintErrors()
        paintGuard()
    }
    draft.light?.invoke()

    // ── behavior
    body.addView(section("رفتار هنگام اجرا"))
    body.addView(label(behaviorLine(draft), tint = palette.subtle))

    // ── delete
    if (original != null) {
        body.addView(
            action2("حذف طرح") {
                val fresh = controller.snapshot()
                if (fresh.pendingFor(original.id) != null) {
                    alert(PENDING_PLAN_MESSAGE)
                    return@action2
                }
                val strictNow = fresh.strictEnabled
                confirmDanger(
                    title = "حذف طرح",
                    message = "طرح «${original.name}» حذف شود؟",
                    confirmTitle = "حذف",
                    deferred = strictNow
                ) {
                    change(onDone = { closeEditor() }) { controller.deletePlan(original) }
                }
            }.apply { setTextColor(palette.danger) }.tagged("delete"),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18); bottomMargin = dp(12) }
        )
    }

    if (restoreFocus != null) {
        body.post {
            body.findViewWithTag<View>(restoreFocus)
                ?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
        }
    }
}

// ───────────────────────── text helpers ─────────────────────────

private fun strictSubtitle(draft: EditorDraft): String = when {
    !draft.strict -> "وقتی خاموش است، فقط صفحهٔ تمرکز نشان داده می‌شود."
    draft.type == PlanType.APP_LOCK ->
        "روی قفل برنامه‌ها نمایشگر قفل نمی‌شود؛ ولی چون سخت‌گیر روشن است، تنظیمات سیستم و نصب‌کننده همیشه بسته‌اند."
    else -> "هنگام اجرا نمایشگر به‌طور خودکار قفل می‌شود."
}

/** Returns (text, valid). */
private fun guardLineText(draft: EditorDraft): Pair<String, Boolean> {
    val g = draft.guardText.toIntOrNull()
    return when {
        g == null || g !in 0..120 -> "گارد بین ۰ و ۱۲۰ دقیقه است." to false
        draft.effectiveStrict && g < STRICT_MIN_GUARD_MINUTES ->
            "برای طرح سخت‌گیر گارد حداقل $STRICT_MIN_GUARD_MINUTES دقیقه است.".fa() to false
        g == 0 -> "بدون گارد؛ طرح تا لحظهٔ شروع اجرا وارد گارد نمی‌شود." to true
        else -> ("گارد از ساعت ${draft.start.minusMinutes(g.toLong())} شروع می‌شود؛ از آن لحظه تا پایان طرح، " +
            "شل‌کردن طرح یا محافظت کلی فوری نیست و فقط به‌صورت درخواست $LOOSENING_DELAY_HOURS ساعته ثبت می‌شود.").fa() to true
    }
}

private fun behaviorLine(draft: EditorDraft): String = when {
    !draft.enabled -> "طرح خاموش است و اجرا نمی‌شود."
    draft.type == PlanType.APP_LOCK -> "فقط برنامه‌های انتخابی محدود می‌شوند."
    draft.strict -> "هنگام اجرا نمایشگر به‌طور خودکار قفل می‌شود."
    else -> "صفحهٔ تمرکز روی برنامه‌ها قرار می‌گیرد."
}

private fun MainActivity.appNames(packages: Set<String>): String {
    val names = packages.map { pkg ->
        runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrNull() ?: pkg
    }
    return names.sorted().joinToString("، ")
}

// ───────────────────────── private widgets ─────────────────────────

private fun <T : View> T.tagged(key: String): T = apply { tag = key }

private fun MainActivity.dayGrid(draft: EditorDraft, redraw: (String) -> Unit): LinearLayout = column().apply {
    week.chunked(4).forEach { group ->
        addView(row().apply {
            group.forEach { day ->
                val selected = day in draft.days
                val index = week.indexOf(day)
                addView(
                    pickChip(dayNames[index], selected) {
                        draft.days = if (selected) draft.days - day else draft.days + day
                        redraw("day_$index")
                    }.tagged("day_$index"),
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(3); marginEnd = dp(3); bottomMargin = dp(6) }
                )
            }
        })
    }
}

private fun MainActivity.typeCard(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit): LinearLayout =
    row().apply {
        background = box(if (selected) palette.accent else palette.surface)
        setPadding(dp(14), dp(12), dp(14), dp(12))
        isClickable = true
        isFocusable = true
        contentDescription = "$title، $subtitle"
        setOnClickListener { onClick() }
        setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = RadioButton::class.java.name
                info.isCheckable = true
                info.isChecked = selected
            }
        })
        addView(label(if (selected) "◉" else "○", 20, if (selected) palette.background else palette.subtle))
        flex(column().apply {
            addView(label(title, 18, if (selected) palette.background else palette.ink))
            addView(label(subtitle, 14, if (selected) palette.background else palette.subtle))
        })
    }

private fun MainActivity.timeBox(title: String, time: LocalTime, onClick: () -> Unit): LinearLayout = column().apply {
    background = box(palette.surface)
    setPadding(dp(14), dp(12), dp(14), dp(12))
    isClickable = true
    isFocusable = true
    contentDescription = "$title، ${spokenTime(time.toString())}".fa()
    setOnClickListener { onClick() }
    addView(label(title, 14, palette.subtle))
    addView(label(time.toString().fa(), 24))
}

/** Selection chip: "✓" prefix + isSelected + spoken state, so colour is never the only signal. */
private fun MainActivity.stylePick(b: Button, title: String, selected: Boolean, description: String) {
    b.text = (if (selected) "✓ " else "") + title
    b.setTextColor(if (selected) palette.background else palette.accent)
    b.background = pressable(box(if (selected) palette.accent else palette.inset))
    b.isSelected = selected
    b.contentDescription = "$description، ${if (selected) "انتخاب‌شده" else "انتخاب‌نشده"}"
}

/** Named pickChip on purpose: UiKit.chip(text,tint) and PixelTheme.chip(...) already exist. */
private fun MainActivity.pickChip(
    title: String,
    selected: Boolean,
    description: String = title,
    onClick: () -> Unit
): Button = Button(this).apply {
    textSize = 16f
    minimumHeight = dp(48)
    minimumWidth = dp(48)
    isClickable = true
    isFocusable = true
    setPadding(dp(6), dp(6), dp(6), dp(6))
    stylePick(this, title, selected, description)
    setOnClickListener { onClick() }
}

// ───────────────────────── legacy bridge (0.3.6 HomeScreen) ─────────────────────────

/**
 * LEGACY bridge for the 0.3.6 HomeScreen, which calls editor(p)/editor(null).
 * Routes to the new full-screen editor. Removed when Opus UI part 3 replaces Home.
 */
fun MainActivity.editor(original: Plan?) {
    openEditor(original)
}
