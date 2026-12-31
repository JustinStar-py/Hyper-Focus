package ir.night.guard

import android.app.TimePickerDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.TextView
import java.time.DayOfWeek
import java.time.Duration
import java.time.LocalTime
import java.util.UUID

/** Same wording as PolicyCoordinator's exception, so UI and engine agree. */
const val PENDING_PLAN_MESSAGE = PolicyMessages.PENDING_PLAN_EXISTS

/**
 * strict on an APP_LOCK plan counts as "strict plan enabled" (Settings/installer always closed),
 * although display() does not lock the screen for it. The UI says so honestly (strictSubtitle).
 */
private const val STRICT_ON_APP_LOCK = true

// ───────────────────────── small shared helpers ─────────────────────────

fun MainActivity.cardTitle(value: String, size: Int = 18): TextView = heading(value, size)

/** Section title (TalkBack heading). Kept for callers; editor uses grouped cards. */
fun MainActivity.section(value: String): LinearLayout = column().apply {
    setPadding(0, dp(Space.MD), 0, dp(Space.XS))
    addView(heading(value, 18))
    addDivider(Space.XS)
}

/** "حذف طرح" for a pending delete, otherwise "تغییر طرح". Reusable by the home screen. */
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
        if (start == end) list.add(PolicyMessages.SAME_START_END)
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

    if (original == null) {
        body.addView(
            hint("تا وقتی ذخیره نکرده‌ای، هیچ محدودیتی اعمال نمی‌شود."),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) }
        )
    } else if (strictEnabled) {
        banner(
            "اگر تغییری حفاظت را شل کند، ذخیره‌اش درخواست ثبت می‌کند و بعد از $LOOSENING_DELAY_HOURS ساعت و در اولین فرصت خارج از گارد یا اجرا اعمال می‌شود.".fa(),
            palette.accent,
            palette.accentContainer,
            R.drawable.ic_hourglass
        )
    }

    if (pending != null) {
        accentCard(palette.guard, palette.guardContainer) {
            addView(label("این طرح یک درخواست در انتظار دارد؛ تا لغو یا اعمال آن، ویرایش یا حذف طرح ممکن نیست.", 14, palette.ink))
            addView(planPendingLine(s, pending))
        }
    }

    // Validation errors live region
    val errorBox = column().apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    body.addView(errorBox)
    var shownIssues: List<String>? = null
    fun paintErrors() {
        val list = if (draft.attempted) draft.issues() else emptyList()
        if (list == shownIssues) return
        shownIssues = list
        errorBox.removeAllViews()
        if (list.isNotEmpty()) {
            val boxPanel = column().apply {
                background = box(palette.dangerContainer, Radius.MD, withAlpha(palette.danger, 0x88))
                setPadding(dp(Space.MD), dp(Space.MD), dp(Space.MD), dp(Space.MD))
                list.forEach { msg ->
                    addView(row().apply {
                        addView(iconView(R.drawable.ic_warn, 16, palette.danger))
                        addView(hSpacer(Space.SM))
                        flex(label(msg, 14, palette.danger, bold = true))
                    })
                }
            }
            errorBox.addView(boxPanel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
        }
    }

    // ── Card 1: Name & switches
    card {
        addView(heading("نام و وضعیت", 18))
        addView(spacer(Space.SM))
        addView(field("نام طرح (مثلاً خواب شبانه)", draft.name).apply {
            watch { draft.name = text.toString(); draft.light?.invoke() }
        })
        addView(spacer(Space.MD))
        addView(
            switchRow("طرح روشن", "وقتی خاموش است، در هیچ ساعتی اجرا نمی‌شود.", draft.enabled, lockReason == null, lockReason) {
                draft.enabled = !draft.enabled
                redraw("enabled")
            }.tagged("enabled")
        )
        addDivider(Space.XS)
        addView(
            switchRow("سخت‌گیر هنگام اجرا", strictSubtitle(draft), draft.strict, lockReason == null, lockReason) {
                draft.strict = !draft.strict
                if (draft.strict) draft.raiseGuardForStrict()
                redraw("strict")
            }.tagged("strict")
        )
        if (draft.effectiveStrict && draft.enabled) {
            addView(spacer(Space.XS))
            addView(hint("با طرح سخت‌گیر روشن و محافظت کلی روشن، تنظیمات سیستم و نصب‌کننده همیشه بسته‌اند.", palette.guard))
        }
        addDivider(Space.XS)
        val muteSubtitle = "فقط هنگام اجرای همین طرح اثر دارد (مستقل از سخت‌گیری)." +
            if (!s.settings.muteMessages) " سوییچ کلی بی‌صدا کردن در تنظیمات خاموش است." else ""
        addView(
            switchRow("بی‌صدا کردن پیام‌ها در زمان اجرا", muteSubtitle, draft.mute, lockReason == null, lockReason) {
                draft.mute = !draft.mute
                redraw("mute")
            }.tagged("mute")
        )
    }

    // ── Card 2: Lock type
    card {
        addView(heading("نوع قفل", 18))
        addView(spacer(Space.SM))
        addView(
            typeCard("قفل گوشی", "در زمان اجرا دسترسی به گوشی محدود می‌شود.", draft.type == PlanType.PHONE_LOCK) {
                if (draft.type != PlanType.PHONE_LOCK) { draft.type = PlanType.PHONE_LOCK; redraw("type_phone") }
            }.tagged("type_phone"),
            LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) }
        )
        addView(
            typeCard("قفل برنامه‌ها", "فقط برنامه‌های انتخابی محدود می‌شوند.", draft.type == PlanType.APP_LOCK) {
                if (draft.type != PlanType.APP_LOCK) { draft.type = PlanType.APP_LOCK; redraw("type_app") }
            }.tagged("type_app")
        )
        if (draft.type == PlanType.APP_LOCK) {
            addView(spacer(Space.MD))
            addView(action("انتخاب برنامه‌ها · ${draft.apps.size}".fa()) {
                appPicker(draft.apps) { draft.apps = it; redraw("apps") }
            }.tagged("apps"), LinearLayout.LayoutParams(-1, -2))
            if (draft.apps.isNotEmpty()) {
                addView(spacer(Space.XS))
                val namesView = hint("")
                addView(namesView)
                AppDisplayCache.bindLabelsAsync(this@editorPage, draft.apps, namesView)
            }
        }
    }

    // ── Card 3: Run time & days
    card {
        addView(heading("زمان و روزهای شروع", 18))
        addView(hint("زمان‌ها به وقت تهران هستند."))
        addView(spacer(Space.SM))
        addView(row().apply {
            addView(
                timeBox("شروع", draft.start) { pickTime(draft.start) { draft.start = it; redraw("start") } }.tagged("start"),
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(Space.SM) }
            )
            addView(
                timeBox("پایان", draft.end) { pickTime(draft.end) { draft.end = it; redraw("end") } }.tagged("end"),
                LinearLayout.LayoutParams(0, -2, 1f)
            )
        })
        val minutes = Duration.between(draft.start, draft.end).toMinutes().let { if (it <= 0) it + 24 * 60 else it }
        addView(spacer(Space.SM))
        addWrap(
            statusPill(
                ("مدت: ${minutes / 60} ساعت و ${minutes % 60} دقیقه" +
                    if (draft.end <= draft.start) " · پایان در روز بعد" else "").fa(),
                palette.accent,
                palette.accentContainer
            )
        )

        addDivider(Space.MD)

        addView(row().apply {
            listOf(
                "هر روز" to week.toSet(),
                "شنبه تا ۴شنبه" to week.subList(0, 5).toSet(),
                "پنجشنبه و جمعه" to week.subList(5, 7).toSet()
            ).forEachIndexed { i, (title, set) ->
                val isMatch = draft.days == set
                addView(
                    chip(title, isMatch) { draft.days = set; redraw("days_$i") }.tagged("days_$i"),
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (i > 0) marginStart = dp(6)
                    }
                )
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) })
        addView(dayGrid(draft) { redraw(it) })
    }

    // ── Card 4: Guard
    card {
        addView(heading("گارد پیش از شروع", 18))
        addView(spacer(Space.SM))
        val presets = if (draft.effectiveStrict) listOf(30, 60, 120) else listOf(0, 15, 30, 60, 120)
        val presetChips = mutableListOf<Pair<Button, Int>>()
        addView(row().apply {
            presets.forEachIndexed { idx, n ->
                val b = pickChip(n.toString().fa(), draft.guardText.toIntOrNull() == n, "$n دقیقه".fa(), showCheckIcon = false) {
                    draft.guardText = n.toString().fa()
                    redraw("guard_$n")
                }.tagged("guard_$n")
                presetChips.add(b to n)
                addView(
                    b,
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (idx > 0) marginStart = dp(4)
                    }
                )
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) })
        addView(field("گارد به دقیقه", draft.guardText, true).apply {
            watch { draft.guardText = text.toString(); draft.light?.invoke() }
        })
        if (draft.effectiveStrict) {
            addView(spacer(Space.XS))
            addView(hint("گارد طرح سخت‌گیر حداقل $STRICT_MIN_GUARD_MINUTES دقیقه است.".fa()))
        }
        val guardView = hint("", palette.guard)
        addView(guardView)

        fun paintGuard() {
            val (text, valid) = guardLineText(draft)
            guardView.text = text
            guardView.setTextColor(if (valid) palette.guard else palette.danger)
            presetChips.forEach { (b, n) ->
                stylePick(b, n.toString().fa(), draft.guardText.toIntOrNull() == n, "$n دقیقه".fa(), showCheckIcon = false)
            }
        }

        draft.light = {
            paintErrors()
            paintGuard()
        }
        draft.light?.invoke()
    }

    // ── Card 5: Behavior summary
    card(elevated = true) {
        addView(heading("خلاصهٔ رفتار هنگام اجرا", 17))
        addView(label(behaviorLine(draft), 14, palette.subtle, bold = false))
    }

    // ── Danger delete
    if (original != null) {
        body.addView(
            action2("حذف طرح", danger = true) {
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
            }.tagged("delete"),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(Space.SM); bottomMargin = dp(Space.MD) }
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

// ───────────────────────── private widgets ─────────────────────────

private fun <T : View> T.tagged(key: String): T = apply { tag = key }

private fun MainActivity.dayGrid(draft: EditorDraft, redraw: (String) -> Unit): LinearLayout = column().apply {
    week.chunked(4).forEachIndexed { rowIdx, group ->
        addView(row().apply {
            group.forEachIndexed { colIdx, day ->
                val selected = day in draft.days
                val index = week.indexOf(day)
                addView(
                    pickChip(dayNames[index], selected) {
                        draft.days = if (selected) draft.days - day else draft.days + day
                        redraw("day_$index")
                    }.tagged("day_$index"),
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (colIdx > 0) marginStart = dp(6)
                        if (rowIdx == 0) bottomMargin = dp(6)
                    }
                )
            }
        })
    }
}

/** Custom radio indicator drawn with crisp vector-clean GradientDrawable rings (no Unicode glyph hacks). */
private fun MainActivity.radioIndicator(selected: Boolean): FrameLayout = FrameLayout(this).apply {
    val outerSize = dp(22)
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(Color.TRANSPARENT)
        setStroke(dp(2), if (selected) palette.accent else palette.subtle)
    }
    if (selected) {
        val dot = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(palette.accent)
            }
        }
        addView(dot, FrameLayout.LayoutParams(dp(10), dp(10), Gravity.CENTER))
    }
    layoutParams = LinearLayout.LayoutParams(outerSize, outerSize).apply { marginEnd = dp(Space.MD) }
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

private fun MainActivity.typeCard(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit): LinearLayout =
    row().apply {
        val bg = if (selected) palette.accentContainer else palette.inset
        val stroke = if (selected) palette.accent else palette.border
        background = pressable(box(bg, Radius.MD, stroke, strokeDp = if (selected) 2 else 1), Radius.MD)
        setPadding(dp(Space.MD), dp(Space.MD), dp(Space.MD), dp(Space.MD))
        isClickable = true
        isFocusable = true
        contentDescription = "$title، $subtitle"
        setOnClickListener { onClick() }
        setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = RadioButton::class.java.name
                info.isCheckable = true
                info.setCheckedCompat(selected)
            }
        })
        addView(radioIndicator(selected))
        flex(column().apply {
            addView(label(title, 16, palette.ink, bold = true))
            addView(label(subtitle, 13, palette.subtle, bold = false))
        })
    }

private fun MainActivity.timeBox(title: String, time: LocalTime, onClick: () -> Unit): LinearLayout = column().apply {
    background = pressable(box(palette.inset, Radius.MD, palette.borderStrong), Radius.MD)
    setPadding(dp(Space.MD), dp(Space.MD), dp(Space.MD), dp(Space.MD))
    isClickable = true
    isFocusable = true
    contentDescription = "$title، ${spokenTime(time.toString())}".fa()
    setOnClickListener { onClick() }
    addView(label(title, 13, palette.subtle, bold = true))
    addView(tabularLabel(time.toString().fa(), 24, palette.accent, bold = true))
}

/** Selection chip using crisp vector checkmark icon (ic_check) + isSelected + spoken state. */
private fun MainActivity.stylePick(
    b: Button,
    title: String,
    selected: Boolean,
    description: String,
    showCheckIcon: Boolean = true
) {
    b.text = title
    val fg = if (selected) palette.onAccent else palette.ink
    val bg = if (selected) palette.accent else palette.inset
    b.setTextColor(fg)
    b.background = pressable(
        box(bg, Radius.MD, if (selected) Color.TRANSPARENT else palette.border),
        Radius.MD
    )
    b.compoundDrawablePadding = dp(3)
    b.setCompoundDrawablesRelative(
        if (selected && showCheckIcon) tintedIcon(R.drawable.ic_check, 12, fg) else null,
        null,
        null,
        null
    )
    b.isSelected = selected
    b.contentDescription = "$description، ${if (selected) "انتخاب‌شده" else "انتخاب‌نشده"}"
}

private fun MainActivity.pickChip(
    title: String,
    selected: Boolean,
    description: String = title,
    showCheckIcon: Boolean = true,
    onClick: () -> Unit
): Button = Button(this).apply {
    textSize = 13f
    isAllCaps = false
    typeface = Typeface.DEFAULT_BOLD
    minimumHeight = dp(48)
    minimumWidth = dp(48)
    isClickable = true
    isFocusable = true
    stateListAnimator = null
    setPadding(dp(4), dp(6), dp(4), dp(6))
    stylePick(this, title, selected, description, showCheckIcon)
    setOnClickListener { onClick() }
}

fun MainActivity.editor(original: Plan?) {
    openEditor(original)
}
