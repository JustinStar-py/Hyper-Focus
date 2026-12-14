// Hyper Focus 0.3.7 — UiKit.kt (UI batch, part 1/5). UNCOMPILED.
// Shared UI helpers used by all screens:
//  heading / chip(text,tint) / accentCard / banner / meter / switchRow(+disabledReason)
//  tabItem / durationText / dayLabel
//  + 0.3.7: ChangeNote, outcomeMessage, changeLockReason, pendingStatusText,
//    pendingLine, confirmDanger (5s countdown, no long-press).
package ir.night.guard

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import java.time.Duration
import java.time.Instant

const val DANGER_COUNTDOWN_SECONDS = 5

fun LinearLayout.addWrap(v: View) {
    addView(v, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.START })
}

/** Title that TalkBack can jump to via headings navigation. */
fun MainActivity.heading(value: String, size: Int = 28): TextView = label(value, size).also {
    it.typeface = Typeface.DEFAULT_BOLD
    if (Build.VERSION.SDK_INT >= 28) it.setAccessibilityHeading(true)
}

/** Small pill. State is carried by the text/glyph, colour is only reinforcement. */
fun MainActivity.chip(text: String, tint: Int): TextView = TextView(this).apply {
    this.text = text
    textSize = 14f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(tint)
    textDirection = View.TEXT_DIRECTION_RTL
    setPadding(dp(10), dp(4), dp(10), dp(4))
    background = GradientDrawable().apply {
        setColor(palette.inset)
        cornerRadius = dp(14).toFloat()
        setStroke(dp(1), tint)
    }
}

/** Card with a coloured 2dp outline, used for "current state" and warnings. */
fun MainActivity.accentCard(accent: Int, content: LinearLayout.() -> Unit) {
    body.addView(column().apply {
        background = GradientDrawable().apply {
            setColor(palette.surface)
            cornerRadius = dp(8).toFloat()
            setStroke(dp(2), accent)
        }
        setPadding(dp(14), dp(12), dp(14), dp(14))
        content()
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
}

fun MainActivity.banner(
    message: String,
    tint: Int,
    actionTitle: String? = null,
    click: () -> Unit = {}
) {
    body.addView(column().apply {
        background = GradientDrawable().apply {
            setColor(palette.surface)
            cornerRadius = dp(8).toFloat()
            setStroke(dp(2), tint)
        }
        setPadding(dp(14), dp(10), dp(14), dp(10))
        addView(label("⚠  $message", 16, palette.ink))
        if (actionTitle != null) addView(action(actionTitle) { click() })
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
}

/** Continuous progress bar (filled from the start side, i.e. right in RTL). */
fun MainActivity.meter(fraction: Float, tint: Int): LinearLayout = row().apply {
    val f = fraction.coerceIn(0f, 1f)
    setPadding(0, dp(8), 0, dp(4))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    addView(View(context).apply { setBackgroundColor(tint) }, LinearLayout.LayoutParams(0, dp(8), f))
    addView(View(context).apply { setBackgroundColor(palette.border) }, LinearLayout.LayoutParams(0, dp(8), 1f - f))
}

/**
 * One accessible row = label + subtitle + switch. The whole row is the touch target.
 *
 * A LOCKED row (enabled=false) is still tappable and explains itself via [disabledReason].
 * For TalkBack the node stays "enabled" when a reason exists, otherwise TalkBack refuses to
 * activate it and the user never hears why. The state is announced as "قفل‌شده".
 *
 * Do NOT use `enabled = canDisableMaster` for protection switches: loosening is a request now,
 * never a refusal. Lock only for [changeLockReason] (suspect clock).
 */
fun MainActivity.switchRow(
    title: String,
    subtitle: String?,
    on: Boolean,
    enabled: Boolean,
    disabledReason: String?,
    titleSize: Int = 18,
    click: () -> Unit
): LinearLayout {
    val locked = !enabled
    val sw = Switch(this).apply {
        isChecked = on
        isEnabled = enabled
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    return row().apply {
        minimumHeight = dp(56)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        isClickable = true
        isFocusable = true
        contentDescription = listOfNotNull(title, subtitle, if (locked) "قفل‌شده" else null).joinToString("، ")
        flex(column().apply {
            addView(label(title, titleSize, if (enabled) palette.ink else palette.subtle))
            if (subtitle != null) addView(label(subtitle, 14, palette.subtle))
        })
        addView(sw)
        setOnClickListener { if (enabled) click() else disabledReason?.let { alert(it) } }
        setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.isChecked = on
                info.isEnabled = enabled || disabledReason != null
                if (locked && disabledReason != null) {
                    info.addAction(
                        AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_CLICK, "نمایش علت قفل"
                        )
                    )
                }
            }
        })
    }
}

fun MainActivity.tabItem(title: String, selected: Boolean, click: () -> Unit): TextView = TextView(this).apply {
    text = title
    textSize = 15f
    gravity = Gravity.CENTER
    minimumHeight = dp(56)
    typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
    setTextColor(if (selected) palette.accent else palette.subtle)
    background = GradientDrawable().apply {
        setColor(if (selected) palette.inset else Color.TRANSPARENT)
        cornerRadius = dp(8).toFloat()
        if (selected) setStroke(dp(2), palette.accent)
    }
    isClickable = true
    isFocusable = true
    isSelected = selected
    contentDescription = if (selected) "$title، تب انتخاب‌شده" else "$title، تب"
    setOnClickListener { click() }
}

fun durationText(from: Instant, to: Instant): String {
    val minutes = (Duration.between(from, to).seconds + 59) / 60
    if (minutes <= 0) return "کمتر از یک دقیقه"
    val h = minutes / 60
    val m = minutes % 60
    return when {
        h == 0L -> "$m دقیقه"
        m == 0L -> "$h ساعت"
        else -> "$h ساعت و $m دقیقه"
    }.fa()
}

/** "امروز" / "فردا" / weekday name, in the policy (Tehran) zone. */
fun dayLabel(s: ProtectionSnapshot, at: Instant): String {
    val zone = PolicyClock.zone
    val day = at.atZone(zone).toLocalDate()
    val today = s.now.atZone(zone).toLocalDate()
    return when (day) {
        today -> "امروز"
        today.plusDays(1) -> "فردا"
        else -> dayNames[week.indexOf(day.dayOfWeek)]
    }
}

// ───────────────────────── 0.3.7: delayed-change helpers ─────────────────────────

/**
 * Screens that can produce PARTIAL pass this so the message says exactly what
 * was applied now and what is waiting.
 */
class ChangeNote(val applied: String, val waiting: String)

private fun requestedSentence(): String =
    "بعد از $LOOSENING_DELAY_HOURS ساعت و در اولین فرصت خارج از گارد یا اجرا اعمال می‌شود.".fa()

/** Message shown after a successful change(); null = nothing to say (APPLIED). */
fun outcomeMessage(outcome: ChangeOutcome?, note: ChangeNote?): String? = when (outcome) {
    null, ChangeOutcome.APPLIED -> null
    ChangeOutcome.REQUESTED -> "ثبت شد؛ ${requestedSentence()}"
    ChangeOutcome.PARTIAL ->
        if (note != null) {
            "همین حالا اعمال شد: ${note.applied}\n\nدر انتظار: ${note.waiting}\n${requestedSentence()}"
        } else {
            "بخش سخت‌گیرانهٔ تغییر همین حالا اعمال شد. بخش شل‌کننده به‌صورت درخواست ثبت شد؛ ${requestedSentence()}"
        }
}

/** Non-null while filing/changing is blocked (suspect clock). Use as switchRow disabledReason. */
fun ProtectionSnapshot.changeLockReason(): String? =
    if (tamperLocked) "ساعت دستگاه مشکوک است؛ تغییرات فعلاً قفل‌اند." else null

/** One-line status for a waiting request, shown under the switch it belongs to. */
fun pendingStatusText(what: String, s: ProtectionSnapshot): String = buildString {
    append("در انتظار: $what. ")
    append(requestedSentence())
    if (s.tamperLocked) append(" ساعت دستگاه مشکوک است؛ تا روشن‌شدن موضوع اعمال نمی‌شود.")
    else if (!s.looseningWindowOpen) append(" الان پنجرهٔ اعمال بسته است (گارد یا اجرا).")
}.fa()

/** Pending status + immediate "cancel request" button. Add the result to a card. */
fun MainActivity.pendingLine(
    text: String,
    cancelTitle: String = "لغو درخواست",
    tint: Int = palette.guard,
    onCancel: () -> Unit
): LinearLayout = column().apply {
    setPadding(dp(4), dp(2), dp(4), dp(6))
    addView(label("⏳  $text", 14, tint))
    addWrap(action2(cancelTitle) { onCancel() }.also { it.contentDescription = "$cancelTitle. $text" })
}

/**
 * Separate confirmation step for dangerous changes (master off, strict plan off, ...).
 * The confirm button is disabled for [seconds] with a visible countdown (no long-press;
 * TalkBack announces when it becomes active).
 *
 * [deferred] = a loosening request will be filed (strict enabled), not an instant change.
 */
fun MainActivity.confirmDanger(
    title: String,
    message: String,
    confirmTitle: String,
    deferred: Boolean = false,
    seconds: Int = DANGER_COUNTDOWN_SECONDS,
    onConfirm: () -> Unit
) {
    val extra = if (deferred) {
        "\n\nاین کار فوری نیست: یک درخواست ثبت می‌شود و ${requestedSentence()} تا آن موقع می‌توانی لغوش کنی."
    } else ""
    val dlg: AlertDialog = dialog()
        .setTitle(title)
        .setMessage(message + extra)
        .setNegativeButton("انصراف", null)
        .setPositiveButton(confirmTitle) { _, _ -> onConfirm() }
        .create()
    var timer: CountDownTimer? = null
    dlg.setOnShowListener {
        val ok = dlg.getButton(AlertDialog.BUTTON_POSITIVE)
        ok.isEnabled = false
        timer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(msLeft: Long) {
                ok.text = "$confirmTitle (${(msLeft + 999) / 1000})".fa()
            }

            override fun onFinish() {
                ok.text = confirmTitle
                ok.isEnabled = true
                ok.announceForAccessibility("دکمهٔ $confirmTitle فعال شد")
            }
        }.also { it.start() }
    }
    dlg.setOnDismissListener {
        timer?.cancel()
        if (dangerDialog === dlg) dangerDialog = null
    }
    dangerDialog = dlg
    dlg.show()
}

// ───────────────────────── legacy bridges (0.3.6 screens) ─────────────────────────

/**
 * LEGACY bridge for the 0.3.6 Home/Settings screens, which call toggle().
 * Thin wrapper over the 7-param switchRow (no subtitle, no lock reason).
 * The Opus UI parts 3–5 replace those screens — this bridge goes away with them.
 * Do NOT use in new code; use switchRow() directly.
 */
fun MainActivity.toggle(title: String, on: Boolean, enabled: Boolean, click: () -> Unit): LinearLayout =
    switchRow(title, null, on, enabled, null, click = click)
