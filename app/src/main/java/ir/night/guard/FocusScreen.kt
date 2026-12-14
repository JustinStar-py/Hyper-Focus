package ir.night.guard

import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.text.InputType
import android.view.Gravity
import android.widget.LinearLayout

fun MainActivity.focus(s: ProtectionSnapshot) {
    card(elevated = true) {
        gravity = Gravity.CENTER_HORIZONTAL
        addView(
            artBadge(R.drawable.pixel_lock, 76, palette.activeContainer),
            LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(Space.MD)
            }
        )
        addView(label("وقتِ تمرکز", 24, palette.ink, bold = true).apply { gravity = Gravity.CENTER })
        if (s.timerActive) {
            addView(counter(s), LinearLayout.LayoutParams(-1, -2))
        }
        val releaseLabel = s.release()?.let { "محدود تا ساعت ${clock(it)}" }
            ?: "محدودیت پیوسته فعال است"
        addView(
            statusPill(releaseLabel, palette.active, palette.activeContainer, R.drawable.ic_lock_sm),
            LinearLayout.LayoutParams(-2, -2).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(Space.SM)
                bottomMargin = dp(Space.LG)
            }
        )
        addView(action("تماس ضروری", iconRes = R.drawable.ic_phone_call) { dial() }, LinearLayout.LayoutParams(-1, -2))
        addView(spacer(Space.SM))
        addView(action("ارسال پیامک", iconRes = R.drawable.ic_sms) { sms() }, LinearLayout.LayoutParams(-1, -2))
        addView(spacer(Space.SM))
        addView(action2("تنظیم آلارم", iconRes = R.drawable.ic_alarm) { safeStart(Intent(AlarmClock.ACTION_SET_ALARM)) }, LinearLayout.LayoutParams(-1, -2))
    }
}

private fun MainActivity.dial() {
    val wrap = column().apply { setPadding(dp(20), dp(12), dp(20), dp(4)) }
    val input = field("شماره تماس (یا خالی برای شماره‌گیر)")
    input.inputType = InputType.TYPE_CLASS_PHONE
    wrap.addView(input)
    dialog()
        .setTitle("تماس ضروری")
        .setView(wrap)
        .setNegativeButton("انصراف", null)
        .setNeutralButton("شماره‌گیر سیستم") { _, _ ->
            safeStart(Intent(Intent.ACTION_DIAL))
        }
        .setPositiveButton("باز کردن شماره‌گیر") { _, _ ->
            val number = input.text.toString().trim()
            // Always use system dialer for calls and emergency numbers. Never intercept emergency calls.
            val intent = if (number.isBlank()) {
                Intent(Intent.ACTION_DIAL)
            } else {
                Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))
            }
            safeStart(intent)
        }.show()
}

/**
 * Uses the default SMS app (already in safeCommunicationPackages -> exempt) via ACTION_SENDTO
 * instead of direct SMS sending, avoiding runtime permission dialogs blocked during sensitive protection.
 */
private fun MainActivity.sms() {
    val panel = column().apply {
        setPadding(dp(20), dp(12), dp(20), dp(4))
    }
    val number = field("شماره گیرنده (یا خالی برای برنامهٔ پیامک)").apply {
        inputType = InputType.TYPE_CLASS_PHONE
    }
    val message = field("متن پیامک (اختیاری)").apply {
        isSingleLine = false
        minLines = 3
        gravity = Gravity.TOP or Gravity.START
    }
    panel.addView(number, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
    panel.addView(message, LinearLayout.LayoutParams(-1, -2))
    dialog()
        .setTitle("ارسال پیامک")
        .setView(panel)
        .setNegativeButton("انصراف", null)
        .setNeutralButton("برنامهٔ پیامک") { _, _ ->
            safeStart(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:")))
        }
        .setPositiveButton("باز کردن در پیامک") { _, _ ->
            val to = number.text.toString().trim()
            val body = message.text.toString()
            val uri = if (to.isBlank()) Uri.parse("smsto:") else Uri.fromParts("smsto", to, null)
            val intent = Intent(Intent.ACTION_SENDTO, uri).apply {
                if (body.isNotBlank()) putExtra("sms_body", body)
            }
            safeStart(intent)
        }.show()
}
