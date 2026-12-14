// Hyper Focus 0.3.7 — PixelTheme.kt (UI batch, part 1/5). UNCOMPILED.
// Fixes vs the uiux draft (would not have compiled):
//  - removed unused androidx ContextCompat import (and unused StateListDrawable)
//  - LinearLayout.addDivider(): used palette/dp that don't exist on a LinearLayout receiver
//  - legacy switchRow: `this@switchRow.context` (MainActivity has no .context)
//  - art(): ImageView has no setFilterBitmap -> applied on the drawable
package ir.night.guard

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.*

enum class MotionTier { OFF, LITE, FULL }

class PixelTheme(val light: Boolean) {
    private fun color(dark: String, day: String) = Color.parseColor(if (light) day else dark)
    val background = color("#03050B", "#EDF2FF")
    val surface = color("#101726", "#FFFFFF")
    val inset = color("#172238", "#DFE9FF")
    val ink = color("#F2F5FF", "#102040")
    val subtle = color("#A7B5D1", "#465678")
    val accent = color("#8FAEFF", "#254FA9")
    val active = color("#50DBB3", "#00604A")
    val guard = color("#FFC66D", "#834500")
    val danger = color("#FF818C", "#AB1F39")
    val border = color("#293A58", "#BDCDEF")
    val codeBackground = color("#0B1220", "#F5F8FF")
    val codeInk = color("#E8EEFF", "#102040")
}

fun MainActivity.dp(n: Int) = (resources.displayMetrics.density * n + .5f).toInt()

fun MainActivity.box(color: Int, radius: Int = 8) = GradientDrawable().also {
    it.setColor(color)
    it.cornerRadius = dp(radius).toFloat()
    it.setStroke(dp(1), palette.border)
}

fun MainActivity.pressable(base: GradientDrawable, radius: Int = 8): RippleDrawable {
    val ripple = ColorStateList.valueOf(palette.accent)
    val mask = GradientDrawable().also {
        it.setColor(Color.WHITE)
        it.cornerRadius = dp(radius).toFloat()
    }
    return RippleDrawable(ripple, base, mask)
}

fun MainActivity.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

fun MainActivity.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

fun LinearLayout.flex(v: View) = addView(v, LinearLayout.LayoutParams(0, -2, 1f))

/** Views are always created with the activity as context, so the cast is safe. */
fun LinearLayout.addDivider() {
    val a = context as MainActivity
    addView(View(a).apply { setBackgroundColor(a.palette.border) }, LinearLayout.LayoutParams(-1, a.dp(1)))
}

fun MainActivity.label(value: String, size: Int = 16, tint: Int = palette.ink, bold: Boolean = size >= 20) =
    TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(tint)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(6), dp(5), dp(6), dp(5))
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        textDirection = View.TEXT_DIRECTION_RTL
    }

fun MainActivity.spokenTime(text: String): String {
    val parts = text.trim().split(":")
    val hours = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minutes = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return "$hours ساعت و $minutes دقیقه"
}

fun MainActivity.action(title: String, primary: Boolean = false, enabled: Boolean = true, click: () -> Unit) =
    Button(this).apply {
        text = title
        textSize = 16f
        isEnabled = enabled
        isClickable = enabled
        minimumHeight = dp(52)
        minimumWidth = dp(48)
        setTextColor(if (!enabled) palette.subtle else if (primary) palette.background else palette.accent)
        background = pressable(box(if (primary && enabled) palette.accent else palette.inset))
        setPadding(dp(6), dp(6), dp(6), dp(6))
        setOnClickListener { click() }
    }

fun MainActivity.action2(title: String, enabled: Boolean = true, click: () -> Unit) =
    Button(this).apply {
        text = title
        textSize = 16f
        isEnabled = enabled
        isClickable = enabled
        minimumHeight = dp(52)
        minimumWidth = dp(48)
        setTextColor(if (enabled) palette.ink else palette.subtle)
        background = pressable(box(palette.surface))
        setPadding(dp(6), dp(6), dp(6), dp(6))
        setOnClickListener { click() }
    }

/**
 * LEGACY plain switch (5 params). A disabled one silently reverts — do NOT use it for
 * protection settings; use the 7-param switchRow in UiKit.kt (disabledReason, tap -> reason).
 */
fun MainActivity.switchRow(title: String, subtitle: String?, on: Boolean, enabled: Boolean, click: (Boolean) -> Unit) =
    row().apply {
        val info = column().apply {
            addView(label(title, 18))
            if (!subtitle.isNullOrBlank()) addView(label(subtitle, 14, palette.subtle))
        }
        flex(info)
        val switch = Switch(this@switchRow).apply {
            isChecked = on
            isEnabled = enabled
            contentDescription = title
            minimumHeight = dp(52)
            minimumWidth = dp(52)
            setOnCheckedChangeListener { _, checked ->
                if (enabled) click(checked)
                else isChecked = on
            }
        }
        addView(switch)
    }

fun MainActivity.art(id: Int, size: Int, contentDescription: String? = null) = ImageView(this).apply {
    setImageResource(id)
    drawable?.mutate()?.setFilterBitmap(false)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { gravity = Gravity.CENTER }
    importantForAccessibility = if (contentDescription.isNullOrBlank()) View.IMPORTANT_FOR_ACCESSIBILITY_NO
    else View.IMPORTANT_FOR_ACCESSIBILITY_YES
    this.contentDescription = contentDescription
}

fun MainActivity.card(content: LinearLayout.() -> Unit) =
    column().apply {
        background = box(palette.surface)
        setPadding(dp(14), dp(12), dp(14), dp(14))
        content()
    }.also {
        body.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
    }

fun MainActivity.stripeCard(stripe: Int, content: LinearLayout.() -> Unit) =
    row().apply {
        background = box(palette.surface)
        setPadding(0, dp(12), dp(14), dp(14))
        addView(View(context).apply { setBackgroundColor(stripe) }, LinearLayout.LayoutParams(dp(5), -1).apply {
            marginEnd = dp(12)
        })
        addView(column().apply { content() }, LinearLayout.LayoutParams(0, -2, 1f))
    }.also {
        body.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
    }

fun MainActivity.progress(filled: Int, count: Int) = row().apply {
    setPadding(0, dp(10), 0, dp(6))
    repeat(count) { i ->
        addView(View(context).apply { setBackgroundColor(if (i < filled) palette.accent else palette.border) },
            LinearLayout.LayoutParams(0, dp(8), 1f).apply { marginEnd = dp(3) })
    }
}

fun MainActivity.chip(title: String, selected: Boolean, contentDescription: String? = null, click: () -> Unit) =
    Button(this).apply {
        text = title
        textSize = 16f
        minimumHeight = dp(52)
        isSelected = selected
        isClickable = true
        isFocusable = true
        setTextColor(if (selected) palette.background else palette.accent)
        background = pressable(box(if (selected) palette.accent else palette.inset))
        this.contentDescription = contentDescription ?: title
        setOnClickListener { click() }
    }

fun MainActivity.segmented(options: List<String>, selected: Int, click: (Int) -> Unit) = row().apply {
    options.forEachIndexed { i, title ->
        flex(chip(title, i == selected, title) { click(i) })
    }
}

fun MainActivity.hint(text: String, tint: Int = palette.subtle) =
    TextView(this).apply {
        this.text = text
        setTextColor(tint)
        textSize = 14f
        setPadding(dp(6), dp(3), dp(6), dp(3))
        textDirection = View.TEXT_DIRECTION_RTL
    }
