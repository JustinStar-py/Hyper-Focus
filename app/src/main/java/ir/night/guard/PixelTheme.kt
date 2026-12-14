package ir.night.guard

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.widget.*

enum class MotionTier { OFF, LITE, FULL }

/** Shared spacing scale (dp). */
object Space {
    const val XS = 4
    const val SM = 8
    const val MD = 12
    const val LG = 16
    const val XL = 24
    const val XXL = 32
}

/** Shared corner radius scale (dp). */
object Radius {
    const val SM = 10
    const val MD = 14
    const val LG = 18
    const val PILL = 999
}

/**
 * Nocturnal Pixel-Art Instrument theme harmonized with pixel_moon / pixel_lock / pixel_timer.
 * Every text/surface pair satisfies >= 4.5:1 body contrast and >= 3:1 large-text contrast in both themes.
 */
class PixelTheme(val light: Boolean) {
    private fun color(dark: String, day: String) = Color.parseColor(if (light) day else dark)

    val background = color("#070B14", "#F2F5FC")
    val surface = color("#101829", "#FFFFFF")
    val surfaceElevated = color("#162138", "#E9EFFB")
    val inset = color("#1B2844", "#E3EBFA")

    val ink = color("#F0F4FF", "#0F1D3A")
    val subtle = color("#9FB0D0", "#4A5B7C")

    val accent = color("#86BFFF", "#1E4DB7")
    val onAccent = color("#071326", "#FFFFFF")
    val accentContainer = color("#193056", "#D8E6FF")

    val active = color("#46DFA9", "#006B4E")
    val activeContainer = color("#0E2F29", "#D6F5EA")

    val guard = color("#FFC85C", "#8C4A00")
    val guardContainer = color("#33260F", "#FFF0D1")

    val danger = color("#FF7B89", "#B4233C")
    val dangerContainer = color("#351620", "#FDE4E8")

    val border = color("#263654", "#CDD9EE")
    val borderStrong = color("#3B527E", "#8FA6D1")

    val codeBackground = color("#0B1220", "#F5F8FF")
    val codeInk = color("#E8EEFF", "#102040")
}

fun Context.dpOf(n: Int): Int = (resources.displayMetrics.density * n + 0.5f).toInt()

fun MainActivity.dp(n: Int) = dpOf(n)

fun MainActivity.box(
    color: Int,
    radius: Int = Radius.MD,
    strokeColor: Int = palette.border,
    strokeDp: Int = 1
) = GradientDrawable().also {
    it.setColor(color)
    it.cornerRadius = dp(radius).toFloat()
    if (strokeDp > 0) it.setStroke(dp(strokeDp), strokeColor)
}

fun MainActivity.pressable(base: Drawable, radius: Int = Radius.MD, rippleColor: Int = palette.accent): RippleDrawable {
    val ripple = ColorStateList.valueOf(withAlpha(rippleColor, if (palette.light) 0x26 else 0x33))
    val mask = GradientDrawable().also {
        it.setColor(Color.WHITE)
        it.cornerRadius = dp(radius).toFloat()
    }
    return RippleDrawable(ripple, base, mask)
}

fun withAlpha(color: Int, alpha: Int): Int =
    (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

/** Rounded inset input background with crisp accent focus ring. */
fun MainActivity.inputBox(): StateListDrawable = StateListDrawable().apply {
    val focused = GradientDrawable().apply {
        setColor(palette.inset)
        cornerRadius = dp(Radius.MD).toFloat()
        setStroke(dp(2), palette.accent)
    }
    val normal = GradientDrawable().apply {
        setColor(palette.inset)
        cornerRadius = dp(Radius.MD).toFloat()
        setStroke(dp(1), palette.border)
    }
    addState(intArrayOf(android.R.attr.state_focused), focused)
    addState(intArrayOf(), normal)
}

fun MainActivity.tintedIcon(resId: Int, sizeDp: Int = 20, tint: Int = palette.ink): Drawable? {
    val d = runCatching { getDrawable(resId)?.mutate() }.getOrNull() ?: return null
    d.setTint(tint)
    val px = dp(sizeDp)
    d.setBounds(0, 0, px, px)
    return d
}

fun MainActivity.iconView(
    resId: Int,
    sizeDp: Int = 20,
    tint: Int = palette.ink,
    contentDescription: String? = null
): ImageView = ImageView(this).apply {
    setImageDrawable(tintedIcon(resId, sizeDp, tint))
    layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    importantForAccessibility = if (contentDescription.isNullOrBlank()) {
        View.IMPORTANT_FOR_ACCESSIBILITY_NO
    } else {
        View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    this.contentDescription = contentDescription
}

fun MainActivity.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

fun MainActivity.row() = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }

fun MainActivity.spacer(heightDp: Int = Space.SM): View = View(this).apply {
    layoutParams = LinearLayout.LayoutParams(-1, dp(heightDp))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

fun MainActivity.hSpacer(widthDp: Int = Space.SM): View = View(this).apply {
    layoutParams = LinearLayout.LayoutParams(dp(widthDp), 1)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

fun LinearLayout.flex(v: View) = addView(v, LinearLayout.LayoutParams(0, -2, 1f))

/** Views are always created with the activity as context, so the cast is safe. */
fun LinearLayout.addDivider(verticalMarginDp: Int = Space.SM) {
    val a = context as MainActivity
    addView(
        View(a).apply { setBackgroundColor(a.palette.border) },
        LinearLayout.LayoutParams(-1, a.dp(1)).apply {
            topMargin = a.dp(verticalMarginDp)
            bottomMargin = a.dp(verticalMarginDp)
        }
    )
}

fun MainActivity.label(
    value: String,
    size: Int = 15,
    tint: Int = palette.ink,
    bold: Boolean = size >= 20
) = TextView(this).apply {
    text = value
    textSize = size.toFloat()
    setTextColor(tint)
    if (bold) typeface = Typeface.DEFAULT_BOLD
    setLineSpacing(0f, if (size >= 20) 1.22f else 1.38f)
    setPadding(dp(2), dp(3), dp(2), dp(3))
    gravity = Gravity.START or Gravity.CENTER_VERTICAL
    textDirection = View.TEXT_DIRECTION_RTL
}

/** Tabular-numeral text for countdowns and clocks so digits never jitter horizontally. */
fun MainActivity.tabularLabel(
    value: String,
    size: Int = 20,
    tint: Int = palette.ink,
    bold: Boolean = true
) = label(value, size, tint, bold).apply {
    fontFeatureSettings = "tnum"
}

fun MainActivity.spokenTime(text: String): String {
    val parts = text.trim().split(":")
    val hours = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minutes = parts.getOrNull(1)?.toIntOrNull() ?: 0
    return "$hours ساعت و $minutes دقیقه"
}

fun MainActivity.action(
    title: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    iconRes: Int? = null,
    click: () -> Unit
) = Button(this).apply {
    text = title
    textSize = 15f
    isAllCaps = false
    typeface = Typeface.DEFAULT_BOLD
    isEnabled = enabled
    isClickable = enabled
    minimumHeight = dp(50)
    minimumWidth = dp(48)
    gravity = Gravity.CENTER
    val fg = when {
        !enabled -> palette.subtle
        primary -> palette.onAccent
        else -> palette.accent
    }
    val bg = when {
        !enabled -> palette.inset
        primary -> palette.accent
        else -> palette.accentContainer
    }
    val stroke = when {
        !enabled -> palette.border
        primary -> Color.TRANSPARENT
        else -> withAlpha(palette.accent, if (palette.light) 0x44 else 0x55)
    }
    setTextColor(fg)
    background = pressable(
        box(bg, Radius.MD, stroke, strokeDp = if (primary && enabled) 0 else 1),
        Radius.MD,
        if (primary) palette.onAccent else palette.accent
    )
    if (primary && enabled) elevation = dp(2).toFloat()
    stateListAnimator = null
    setPadding(dp(16), dp(10), dp(16), dp(10))
    if (iconRes != null) {
        compoundDrawablePadding = dp(8)
        setCompoundDrawablesRelative(tintedIcon(iconRes, 18, fg), null, null, null)
    }
    setOnClickListener { click() }
}

fun MainActivity.action2(
    title: String,
    enabled: Boolean = true,
    iconRes: Int? = null,
    danger: Boolean = false,
    click: () -> Unit
) = Button(this).apply {
    text = title
    textSize = 15f
    isAllCaps = false
    typeface = Typeface.DEFAULT_BOLD
    isEnabled = enabled
    isClickable = enabled
    minimumHeight = dp(48)
    minimumWidth = dp(48)
    gravity = Gravity.CENTER
    val fg = when {
        !enabled -> palette.subtle
        danger -> palette.danger
        else -> palette.ink
    }
    val bg = if (danger && enabled) palette.dangerContainer else palette.surface
    val stroke = when {
        !enabled -> palette.border
        danger -> withAlpha(palette.danger, 0x66)
        else -> palette.borderStrong
    }
    setTextColor(fg)
    background = pressable(box(bg, Radius.MD, stroke, strokeDp = 1), Radius.MD, if (danger) palette.danger else palette.accent)
    stateListAnimator = null
    setPadding(dp(14), dp(10), dp(14), dp(10))
    if (iconRes != null) {
        compoundDrawablePadding = dp(8)
        setCompoundDrawablesRelative(tintedIcon(iconRes, 18, fg), null, null, null)
    }
    setOnClickListener { click() }
}

fun MainActivity.art(id: Int, size: Int, contentDescription: String? = null) = ImageView(this).apply {
    setImageResource(id)
    drawable?.mutate()?.setFilterBitmap(false)
    layoutParams = LinearLayout.LayoutParams(dp(size), dp(size)).apply { gravity = Gravity.CENTER }
    importantForAccessibility = if (contentDescription.isNullOrBlank()) View.IMPORTANT_FOR_ACCESSIBILITY_NO
    else View.IMPORTANT_FOR_ACCESSIBILITY_YES
    this.contentDescription = contentDescription
}

/** Framed nocturnal artwork medallion for hero / empty states. */
fun MainActivity.artBadge(id: Int, iconSizeDp: Int, containerTint: Int = palette.inset) = FrameLayout(this).apply {
    val pad = dp(12)
    background = box(containerTint, Radius.LG, palette.border, strokeDp = 1)
    setPadding(pad, pad, pad, pad)
    addView(
        art(id, iconSizeDp),
        FrameLayout.LayoutParams(dp(iconSizeDp), dp(iconSizeDp), Gravity.CENTER)
    )
}

fun MainActivity.card(
    elevated: Boolean = false,
    content: LinearLayout.() -> Unit
) = column().apply {
    background = box(
        if (elevated) palette.surfaceElevated else palette.surface,
        Radius.LG,
        if (elevated) palette.borderStrong else palette.border
    )
    setPadding(dp(Space.LG), dp(Space.LG), dp(Space.LG), dp(Space.LG))
    content()
}.also {
    body.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
}

fun MainActivity.progress(filled: Int, count: Int) = row().apply {
    setPadding(0, dp(Space.SM), 0, dp(Space.XS))
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    repeat(count) { i ->
        val seg = View(context).apply {
            background = GradientDrawable().apply {
                setColor(if (i < filled) palette.accent else palette.inset)
                cornerRadius = dp(4).toFloat()
                if (i >= filled) setStroke(dp(1), palette.border)
            }
        }
        addView(
            seg,
            LinearLayout.LayoutParams(0, dp(8), 1f).apply {
                if (i < count - 1) marginEnd = dp(4)
            }
        )
    }
}

fun MainActivity.chip(title: String, selected: Boolean, contentDescription: String? = null, click: () -> Unit) =
    Button(this).apply {
        text = title
        textSize = 13.5f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        minimumHeight = dp(48)
        isSelected = selected
        isClickable = true
        isFocusable = true
        stateListAnimator = null
        val fg = if (selected) palette.onAccent else palette.ink
        val bg = if (selected) palette.accent else palette.inset
        setTextColor(fg)
        background = pressable(box(bg, Radius.MD, if (selected) Color.TRANSPARENT else palette.border), Radius.MD)
        setPadding(dp(8), dp(8), dp(8), dp(8))
        this.contentDescription = contentDescription ?: title
        setOnClickListener { click() }
    }

fun MainActivity.hint(text: String, tint: Int = palette.subtle) =
    TextView(this).apply {
        this.text = text
        setTextColor(tint)
        textSize = 13.5f
        setLineSpacing(0f, 1.35f)
        setPadding(dp(2), dp(3), dp(2), dp(3))
        textDirection = View.TEXT_DIRECTION_RTL
    }
