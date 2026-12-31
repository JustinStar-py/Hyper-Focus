package ir.night.guard

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import java.time.Duration
import java.time.Instant

const val DANGER_COUNTDOWN_SECONDS = 5

/** API 36+ tri-state checked setter with backwards-compatible fallback for API 29-35. */
fun AccessibilityNodeInfo.setCheckedCompat(checked: Boolean) {
    if (Build.VERSION.SDK_INT >= 36) {
        setChecked(
            if (checked) AccessibilityNodeInfo.CHECKED_STATE_TRUE
            else AccessibilityNodeInfo.CHECKED_STATE_FALSE
        )
    } else {
        @Suppress("DEPRECATION")
        isChecked = checked
    }
}

fun LinearLayout.addWrap(v: View) {
    addView(v, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.START })
}

/** Title that TalkBack can jump to via headings navigation. */
fun MainActivity.heading(value: String, size: Int = 24): TextView = label(value, size, palette.ink, bold = true).also {
    it.setPadding(dp(2), dp(4), dp(2), dp(6))
    if (Build.VERSION.SDK_INT >= 28) it.setAccessibilityHeading(true)
}

/** Semantic status pill with optional leading pixel icon. State is carried by text + icon, reinforced by color. */
fun MainActivity.statusPill(
    text: String,
    tint: Int,
    containerTint: Int = palette.inset,
    iconRes: Int? = null
): LinearLayout = row().apply {
    background = GradientDrawable().apply {
        setColor(containerTint)
        cornerRadius = dp(Radius.PILL).toFloat()
        setStroke(dp(1), withAlpha(tint, if (palette.light) 0x55 else 0x66))
    }
    setPadding(dp(10), dp(4), dp(10), dp(4))
    if (iconRes != null) {
        addView(iconView(iconRes, 14, tint))
        addView(hSpacer(5))
    }
    addView(TextView(context).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(tint)
        textDirection = View.TEXT_DIRECTION_RTL
    })
}

/** Small pill kept for compatibility. */
fun MainActivity.chip(text: String, tint: Int): TextView = TextView(this).apply {
    this.text = text
    textSize = 13f
    typeface = Typeface.DEFAULT_BOLD
    setTextColor(tint)
    textDirection = View.TEXT_DIRECTION_RTL
    setPadding(dp(10), dp(4), dp(10), dp(4))
    background = GradientDrawable().apply {
        setColor(palette.inset)
        cornerRadius = dp(Radius.PILL).toFloat()
        setStroke(dp(1), withAlpha(tint, 0x66))
    }
}

/** Card with a subtle coloured outline, used for current state and warnings. */
fun MainActivity.accentCard(accent: Int, containerTint: Int = palette.surface, content: LinearLayout.() -> Unit) {
    body.addView(column().apply {
        background = GradientDrawable().apply {
            setColor(containerTint)
            cornerRadius = dp(Radius.LG).toFloat()
            setStroke(dp(1), withAlpha(accent, if (palette.light) 0x88 else 0xAA))
        }
        setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.LG))
        content()
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
}

fun MainActivity.banner(
    message: String,
    tint: Int,
    containerTint: Int = if (tint == palette.danger) palette.dangerContainer else palette.guardContainer,
    iconRes: Int = R.drawable.ic_warn,
    actionTitle: String? = null,
    click: () -> Unit = {}
) {
    body.addView(column().apply {
        background = GradientDrawable().apply {
            setColor(containerTint)
            cornerRadius = dp(Radius.LG).toFloat()
            setStroke(dp(1), withAlpha(tint, if (palette.light) 0x66 else 0x88))
        }
        setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.MD))
        addView(row().apply {
            gravity = Gravity.TOP
            addView(iconView(iconRes, 20, tint).apply {
                (layoutParams as LinearLayout.LayoutParams).topMargin = dp(3)
            })
            addView(hSpacer(10))
            flex(label(message, 14, palette.ink, bold = false))
        })
        if (actionTitle != null) {
            addView(spacer(Space.SM))
            addView(action(actionTitle) { click() })
        }
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
}

/** Continuous rounded progress bar (filled from the start side, i.e. right in RTL). */
fun MainActivity.meter(fraction: Float, tint: Int): FrameLayout = FrameLayout(this).apply {
    val f = fraction.coerceIn(0f, 1f)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    background = GradientDrawable().apply {
        setColor(palette.inset)
        cornerRadius = dp(Radius.PILL).toFloat()
    }
    val inner = row().apply {
        if (f > 0f) {
            addView(
                View(context).apply {
                    background = GradientDrawable().apply {
                        setColor(tint)
                        cornerRadius = dp(Radius.PILL).toFloat()
                    }
                },
                LinearLayout.LayoutParams(0, dp(8), f)
            )
        }
        if (f < 1f) {
            addView(View(context), LinearLayout.LayoutParams(0, dp(8), 1f - f))
        }
    }
    addView(inner, FrameLayout.LayoutParams(-1, dp(8)))
}

/** Theme-harmonized Switch tinting so Android's legacy teal never clashes with PixelTheme. */
fun MainActivity.themeSwitch(sw: Switch, on: Boolean, enabled: Boolean) {
    val thumbColor = when {
        !enabled -> palette.subtle
        on -> palette.accent
        else -> palette.subtle
    }
    val trackColor = when {
        !enabled -> palette.border
        on -> withAlpha(palette.accent, if (palette.light) 0x55 else 0x66)
        else -> palette.borderStrong
    }
    sw.thumbTintList = ColorStateList.valueOf(thumbColor)
    sw.trackTintList = ColorStateList.valueOf(trackColor)
}

/**
 * One accessible row = label + subtitle + themed switch. The whole row is the touch target.
 *
 * A LOCKED row (enabled=false) is still tappable and explains itself via [disabledReason].
 * For TalkBack the node stays "enabled" when a reason exists, otherwise TalkBack refuses to
 * activate it and the user never hears why. The state is announced as "قفل‌شده".
 */
fun MainActivity.switchRow(
    title: String,
    subtitle: String?,
    on: Boolean,
    enabled: Boolean,
    disabledReason: String?,
    titleSize: Int = 17,
    click: () -> Unit
): LinearLayout {
    val locked = !enabled
    val sw = Switch(this).apply {
        isChecked = on
        isEnabled = enabled
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        themeSwitch(this, on, enabled)
    }
    return row().apply {
        minimumHeight = dp(56)
        setPadding(dp(2), dp(6), dp(2), dp(6))
        isClickable = true
        isFocusable = true
        background = pressable(GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            cornerRadius = dp(Radius.SM).toFloat()
        }, Radius.SM)
        contentDescription = listOfNotNull(title, subtitle, if (locked) "قفل‌شده" else null).joinToString("، ")
        flex(column().apply {
            addView(label(title, titleSize, if (enabled) palette.ink else palette.subtle, bold = titleSize >= 17))
            if (!subtitle.isNullOrBlank()) addView(label(subtitle, 13, palette.subtle, bold = false))
        })
        addView(hSpacer(Space.SM))
        addView(sw)
        setOnClickListener { if (enabled) click() else disabledReason?.let { alert(it) } }
        setAccessibilityDelegate(object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = Switch::class.java.name
                info.isCheckable = true
                info.setCheckedCompat(on)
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

/** Material 3-inspired bottom navigation destination with active tonal pill & crisp pixel vector icon. */
fun MainActivity.tabItem(
    title: String,
    iconRes: Int,
    selected: Boolean,
    click: () -> Unit
): LinearLayout = column().apply {
    gravity = Gravity.CENTER
    minimumHeight = dp(62)
    setPadding(dp(4), dp(6), dp(4), dp(6))
    isClickable = true
    isFocusable = true
    isSelected = selected
    contentDescription = if (selected) "$title، تب انتخاب‌شده" else "$title، تب"
    background = pressable(GradientDrawable().apply {
        setColor(Color.TRANSPARENT)
        cornerRadius = dp(Radius.MD).toFloat()
    }, Radius.MD)

    val pill = FrameLayout(context).apply {
        background = GradientDrawable().apply {
            setColor(if (selected) palette.accentContainer else Color.TRANSPARENT)
            cornerRadius = dp(Radius.PILL).toFloat()
        }
        addView(
            iconView(iconRes, 20, if (selected) palette.accent else palette.subtle),
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
    }
    addView(pill, LinearLayout.LayoutParams(dp(56), dp(30)).apply { bottomMargin = dp(4) })
    addView(TextView(context).apply {
        text = title
        textSize = 12.5f
        gravity = Gravity.CENTER
        typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setTextColor(if (selected) palette.accent else palette.subtle)
    })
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
    if (tamperLocked) PolicyMessages.TAMPER_LOCKED else null

/** Human-readable summary of a pending settings loosening request. */
fun settingsPendingWhat(p: PendingChange.OfSettings): String {
    val parts = ArrayList<String>()
    if (p.base.masterEnabled && !p.target.masterEnabled) parts += "خاموش کردن محافظت کلی"
    if (p.base.lockHoursStart != p.target.lockHoursStart || p.base.lockHoursEnd != p.target.lockHoursEnd) {
        parts += "تغییر ساعت‌های قفل (${p.target.lockHoursStart} تا ${p.target.lockHoursEnd})"
    }
    if (p.base.rejectCalls && !p.target.rejectCalls) parts += "خاموش کردن رد تماس"
    if (p.base.muteMessages && !p.target.muteMessages) parts += "خاموش کردن بی‌صدا کردن پیام‌ها"
    if (!p.base.allowRepeatedCalls && p.target.allowRepeatedCalls) parts += "فعال کردن اجازهٔ تماس تکراری"
    return if (parts.isEmpty()) "تغییر تنظیمات" else parts.joinToString("، ")
}

/** One-line status for a waiting request, shown under the switch it belongs to. */
fun pendingStatusText(what: String, s: ProtectionSnapshot): String = buildString {
    append("در انتظار: $what. ")
    append(requestedSentence())
    if (s.tamperLocked) append(" ساعت دستگاه مشکوک است؛ تا روشن‌شدن موضوع اعمال نمی‌شود.")
    else if (!s.looseningWindowOpen) append(" الان پنجرهٔ اعمال بسته است (گارد یا اجرا).")
}.fa()

/** Pending status container with pixel hourglass icon + immediate "cancel request" button. */
fun MainActivity.pendingLine(
    text: String,
    cancelTitle: String = "لغو درخواست",
    tint: Int = palette.guard,
    onCancel: () -> Unit
): LinearLayout = column().apply {
    background = box(palette.guardContainer, Radius.MD, withAlpha(tint, 0x66))
    setPadding(dp(Space.MD), dp(Space.MD), dp(Space.MD), dp(Space.MD))
    layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(Space.SM) }
    addView(row().apply {
        gravity = Gravity.TOP
        addView(iconView(R.drawable.ic_hourglass, 18, tint).apply {
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(2)
        })
        addView(hSpacer(Space.SM))
        flex(label(text, 13, palette.ink, bold = false))
    })
    addView(spacer(Space.SM))
    addWrap(action2(cancelTitle) { onCancel() }.also { it.contentDescription = "$cancelTitle. $text" })
}

/**
 * Separate confirmation step for dangerous changes (master off, strict plan off, ...).
 * The confirm button is disabled for [seconds] with a visible countdown (no long-press;
 * TalkBack announces when it becomes active).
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
        ok.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        timer = object : CountDownTimer(seconds * 1000L, 1000L) {
            override fun onTick(msLeft: Long) {
                ok.text = "$confirmTitle (${(msLeft + 999) / 1000})".fa()
            }

            override fun onFinish() {
                ok.text = confirmTitle
                ok.isEnabled = true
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
