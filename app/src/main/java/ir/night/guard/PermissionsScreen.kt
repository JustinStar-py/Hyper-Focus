package ir.night.guard

import android.Manifest
import android.app.*
import android.content.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.widget.LinearLayout

fun MainActivity.exact() = Build.VERSION.SDK_INT < 31 ||
    getSystemService(AlarmManager::class.java)?.canScheduleExactAlarms() == true

fun MainActivity.permissions(s: ProtectionSnapshot) {
    val connected = GuardRuntime.focusService != null
    val exactReady = exact()
    val notices = getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() == true
    val battery = getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true
    val sensitiveBlocked = s.sensitiveProtectionActive && connected

    fun permissionRow(
        title: String,
        subtitle: String,
        ok: Boolean,
        buttonTitle: String,
        onClick: () -> Unit
    ): LinearLayout = column().apply {
        addView(row().apply {
            addView(iconView(if (ok) R.drawable.ic_shield_ok else R.drawable.ic_warn, 20, if (ok) palette.active else palette.guard))
            addView(hSpacer(Space.SM))
            flex(column().apply {
                addView(label(title, 15, palette.ink, bold = true))
                addView(label(subtitle, 13, palette.subtle, bold = false))
            })
        })
        addView(spacer(Space.SM))
        addView(
            if (ok) action2(buttonTitle, click = onClick) else action(buttonTitle, click = onClick),
            LinearLayout.LayoutParams(-1, -2)
        )
    }

    card {
        val count = listOf(connected, exactReady, notices, battery).count { it }
        addView(row().apply {
            flex(heading("دسترسی‌ها و پایداری", 20))
            addView(
                statusPill(
                    "$count از ۴".fa(),
                    if (count == 4) palette.active else palette.guard,
                    if (count == 4) palette.activeContainer else palette.guardContainer
                )
            )
        })
        addView(spacer(Space.SM))
        addView(meter(count / 4f, if (count == 4) palette.active else palette.accent), LinearLayout.LayoutParams(-1, dp(8)))
        if (sensitiveBlocked) {
            addView(spacer(Space.SM))
            addView(hint(PolicyMessages.SENSITIVE_LOCKED_ACTION, palette.guard))
        }

        addDivider(Space.MD)

        addView(
            permissionRow(
                title = "سرویس دسترسی‌پذیری",
                subtitle = if (connected) "متصل و در حال پایش پنجره‌ها" else "برای نمایش صفحهٔ تمرکز و قفل صفحه لازم است.",
                ok = connected,
                buttonTitle = if (connected) "مدیریت دسترسی‌پذیری" else "اتصال دسترسی‌پذیری"
            ) {
                if (sensitiveBlocked) {
                    alert(PolicyMessages.SENSITIVE_LOCKED_ACTION)
                    return@permissionRow
                }
                confirm(getString(R.string.focus_accessibility_description)) {
                    safeStart(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        )

        addDivider(Space.MD)

        addView(
            permissionRow(
                title = "زمان‌بندی دقیق",
                subtitle = if (exactReady) "اجرای طرح‌ها سر ساعت دقیق شروع و تمام می‌شود." else "بدون این مجوز اجرای طرح ممکن است با تأخیر انجام شود.",
                ok = exactReady,
                buttonTitle = if (exactReady) "آماده است" else "اجازهٔ زمان‌بندی دقیق"
            ) {
                if (exactReady) {
                    showSnackbar("زمان‌بندی دقیق فعال است.")
                    return@permissionRow
                }
                if (sensitiveBlocked) {
                    alert(PolicyMessages.SENSITIVE_LOCKED_ACTION)
                    return@permissionRow
                }
                if (Build.VERSION.SDK_INT >= 31) {
                    safeStart(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                }
            }
        )

        addDivider(Space.MD)

        addView(
            permissionRow(
                title = "اعلان‌ها",
                subtitle = if (notices) "وضعیت تمرکز و هشدارهای قطع محافظ نمایش داده می‌شوند." else "برای هشدار توقف محافظ و اعلان وضعیت لازم است.",
                ok = notices,
                buttonTitle = if (notices) "تنظیمات اعلان‌ها" else "فعال‌سازی اعلان‌ها"
            ) {
                if (!notices && Build.VERSION.SDK_INT >= 33) {
                    // Granting runtime notification permission does not loosen protection and uses the
                    // scoped self-initiated system dialog window.
                    requestRuntimePermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), MainActivity.REQ_NOTIF_PERM)
                } else if (sensitiveBlocked) {
                    alert(PolicyMessages.SENSITIVE_LOCKED_ACTION)
                } else {
                    safeStart(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                }
            }
        )

        addDivider(Space.MD)

        addView(
            permissionRow(
                title = "باتری و اجرا در پس‌زمینه",
                subtitle = if (battery) "بدون محدودیت بهینه‌سازی باتری اندروید" else "برای جلوگیری از بسته شدن توسط سیستم تنظیم کن.",
                ok = battery,
                buttonTitle = if (battery) "تنظیمات پایداری" else "تنظیمات باتری"
            ) {
                batterySettings(sensitiveBlocked)
            }
        )
    }
}

private fun MainActivity.batterySettings(sensitiveBlocked: Boolean) {
    val pm = getSystemService(PowerManager::class.java)
    val ignoringBattery = pm?.isIgnoringBatteryOptimizations(packageName) == true
    val alarm = getSystemService(AlarmManager::class.java)
    val exactAlarmMissing = Build.VERSION.SDK_INT >= 31 && alarm?.canScheduleExactAlarms() == false
    val isXiaomi = Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true) ||
        Build.BRAND.equals("POCO", ignoreCase = true) ||
        Build.BRAND.equals("Redmi", ignoreCase = true)

    if (!ignoringBattery && !sensitiveBlocked) {
        val openedDirect = runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
            true
        }.getOrDefault(false)
        if (openedDirect && !isXiaomi && !exactAlarmMissing) return
    }

    val steps = ArrayList<String>()
    if (sensitiveBlocked) {
        steps.add("توجه: اکنون محافظت حساس فعال است؛ بازکردن تنظیمات سیستم و شروع خودکار تا پایان محافظت حساس بسته است.")
    }
    if (!ignoringBattery) {
        steps.add("۱. بهینه‌سازی باتری اندروید را برای هایپر فوکوس غیرفعال کن.")
    }
    if (exactAlarmMissing) {
        steps.add("• اجازه «زنگ‌ها و یادآورها» را فعال کن تا قفل دقیق باشد.")
    }
    if (isXiaomi) {
        steps.add("• در HyperOS/POCO: «شروع خودکار» را روشن کن.")
        steps.add("• در «اطلاعات برنامه‌ها»، صرفه‌جویی باتری را روی «بدون محدودیت» انتخاب کن.")
        steps.add("• در صفحه برنامه‌های اخیر، کارت هایپر فوکوس را نگه دار و آیکون قفل را بزن.")
        steps.add("• گزینه «توقف فعالیت برنامه در صورت استفاده نشدن» را خاموش کن.")
    } else if (steps.isEmpty()) {
        steps.add("• بهینه‌سازی باتری برای هایپر فوکوس غیرفعال است. در صورت نیاز، می‌توانی تنظیمات برنامه را بررسی کنی.")
    }

    val builder = dialog()
        .setTitle("تنظیمات پایداری و باتری")
        .setMessage(steps.joinToString("\n\n"))
        .setNegativeButton("بستن", null)

    if (!sensitiveBlocked) {
        builder.setPositiveButton(if (isXiaomi) "باز کردن شروع خودکار" else "اطلاعات برنامه") { _, _ ->
            if (isXiaomi) openHyperOsAutostart() else appInfo()
        }
        if (exactAlarmMissing && Build.VERSION.SDK_INT >= 31) {
            builder.setNeutralButton("اجازه زنگ دقیق") { _, _ ->
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
                }.onFailure { appInfo() }
            }
        } else if (isXiaomi) {
            builder.setNeutralButton("صرفه‌جویی باتری") { _, _ ->
                openHyperOsBatterySaver()
            }
        }
    }
    builder.show()
}

private fun MainActivity.openHyperOsAutostart() {
    val candidates = listOf(
        Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        ),
        Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
    )
    for (intent in candidates) {
        val started = runCatching { startActivity(intent); true }.getOrDefault(false)
        if (started) return
    }
    appInfo()
}

private fun MainActivity.openHyperOsBatterySaver() {
    val intent = Intent().setComponent(
        ComponentName(
            "com.miui.powerkeeper",
            "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
        )
    ).putExtra("package_name", packageName)
        .putExtra("package_label", getString(R.string.app_name))
    val started = runCatching { startActivity(intent); true }.getOrDefault(false)
    if (!started) appInfo()
}

private fun MainActivity.appInfo() {
    safeStart(
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
    )
}
