package ir.night.guard

import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout

fun countdownText(s: ProtectionSnapshot): String {
    val seconds = (s.timerRemainingMillis + 999) / 1000
    return "%02d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60).fa()
}

fun MainActivity.counter(s: ProtectionSnapshot) = tabularLabel(countdownText(s), 48, palette.accent, bold = true).also {
    it.gravity = Gravity.CENTER
    countdown = it
}

/** Styled rounded inset text input with crisp accent focus border. */
fun MainActivity.field(hintText: String, value: String = "", number: Boolean = false) =
    EditText(this).apply {
        if (number) {
            keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩")
            setRawInputType(InputType.TYPE_CLASS_NUMBER)
            fontFeatureSettings = "tnum"
        }
        hint = hintText
        contentDescription = hintText
        setText(value)
        textSize = 15.5f
        setTextColor(palette.ink)
        setHintTextColor(palette.subtle)
        background = inputBox()
        setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.MD))
        minimumHeight = dp(52)
        setSingleLine()
    }

fun MainActivity.timer(s: ProtectionSnapshot) {
    body.addView(heading("تایمر یک‌باره", 26))
    body.addView(spacer(Space.XS))

    card(elevated = s.timerActive) {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(
            artBadge(
                R.drawable.pixel_timer,
                if (s.timerActive) 92 else 84,
                if (s.timerActive) palette.accentContainer else palette.inset
            ),
            LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(Space.LG)
            }
        )

        if (s.timerActive) {
            addView(counter(s), LinearLayout.LayoutParams(-1, -2))
            addView(spacer(Space.SM))

            val total = store.currentTimerDurationMs.coerceAtLeast(s.timerRemainingMillis)
            timerTotalDurationMs = total
            val frac = if (total > 0L) (1f - s.timerRemainingMillis.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
            val meterHost = FrameLayout(this@timer).apply {
                addView(meter(frac, palette.accent), FrameLayout.LayoutParams(-1, dp(8)))
            }
            timerMeter = meterHost
            addView(meterHost, LinearLayout.LayoutParams(-1, dp(8)).apply { bottomMargin = dp(Space.MD) })

            addView(
                statusPill(
                    "پایان در ساعت ${clock(s.now.plusMillis(s.timerRemainingMillis))}",
                    palette.accent,
                    palette.accentContainer,
                    R.drawable.ic_lock_sm
                ),
                LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(Space.LG)
                }
            )
            addView(action("دسترسی‌های ضروری", iconRes = R.drawable.ic_phone_call) { select(0) }, LinearLayout.LayoutParams(-1, -2))
        } else {
            val presets = listOf(5, 15, 30, 60)
            val presetButtons = mutableListOf<Pair<Button, Int>>()
            val input = field("مدت دلخواه (۱ تا ۱۲۰ دقیقه)", timerDraft, true)

            fun stylePresetChip(b: Button, n: Int, selected: Boolean) {
                b.text = "$n دقیقه".fa()
                b.isSelected = selected
                val fg = if (selected) palette.onAccent else palette.ink
                val bg = if (selected) palette.accent else palette.inset
                b.setTextColor(fg)
                b.background = pressable(box(bg, Radius.MD, if (selected) android.graphics.Color.TRANSPARENT else palette.border), Radius.MD)
            }

            fun syncPresets() {
                val cur = input.text.toString().toIntOrNull()
                for ((btn, n) in presetButtons) stylePresetChip(btn, n, cur == n)
            }

            val presetRow = row()
            presets.forEachIndexed { idx, n ->
                val selected = timerDraft.toIntOrNull() == n
                val btn = chip("$n دقیقه".fa(), selected) {
                    val str = n.toString().fa()
                    input.setText(str)
                    input.setSelection(str.length)
                }
                presetButtons += btn to n
                presetRow.addView(
                    btn,
                    LinearLayout.LayoutParams(0, -2, 1f).apply {
                        if (idx > 0) marginStart = dp(6)
                    }
                )
            }
            addView(presetRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })

            input.watch {
                timerDraft = input.text.toString()
                syncPresets()
            }
            addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.SM) })
            addView(
                hint("گوشی تا پایان تایمر به‌طور سخت‌گیرانه محدود می‌ماند و امکان لغو در برنامه وجود ندارد."),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.LG) }
            )
            addView(
                action("شروع قفل یک‌باره", primary = true, iconRes = R.drawable.ic_lock_sm) {
                    val minutes = input.text.toString().toIntOrNull() ?: 0
                    if (minutes !in 1..120) alert("مدت باید بین ۱ و ۱۲۰ دقیقه باشد.")
                    else confirm(s.preview() + "قفل سخت‌گیرانه برای $minutes دقیقه شروع شود؟".fa()) {
                        change { controller.startTimer(minutes) }
                    }
                },
                LinearLayout.LayoutParams(-1, -2)
            )
        }

        if (s.activePlans.isNotEmpty()) {
            addView(spacer(Space.MD))
            addDivider(Space.XS)
            addView(
                label("طرح‌های هم‌زمان: " + s.activePlans.joinToString("، ") { it.name }, 13, palette.subtle, bold = false),
                LinearLayout.LayoutParams(-1, -2)
            )
        }
    }
}
