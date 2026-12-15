package ir.night.guard

import android.Manifest
import android.app.*
import android.app.role.RoleManager
import android.content.*
import android.os.*
import android.provider.Settings
import android.widget.LinearLayout
import java.time.Duration

fun MainActivity.settings(s: ProtectionSnapshot) {
    val config = s.settings
    val settingsLock = s.settingsLockReason()
    val editable = settingsLock == null
    val lockReasonText = settingsLock?.describe()
    val sensitiveBlocked = s.sensitiveProtectionActive && GuardRuntime.focusService != null

    body.addView(heading("تنظیمات", 26))
    body.addView(spacer(Space.XS))

    if (s.clockSuspect) {
        banner("تغییر یا ناهماهنگی ساعت شناسایی شد. ساعت خودکار گوشی را بررسی کن.", palette.guard, palette.guardContainer)
    }

    card {
        addView(heading("محافظت", 20))
        if (lockReasonText != null) {
            addView(hint(lockReasonText, palette.guard))
        }

        val pendingSettings = s.pendingSettings()
        for (req in pendingSettings) {
            addView(pendingLine(pendingStatusText(settingsPendingWhat(req), s)) { cancelRequest(req) })
        }

        addView(spacer(Space.SM))
        addView(row().apply {
            flex(label("ساعت‌های قفل", 16, palette.ink, bold = true))
            when {
                s.lockHoursActive -> addView(statusPill("اکنون فعال", palette.active, palette.activeContainer, R.drawable.ic_lock_sm))
                s.lockHoursGuardActive -> addView(statusPill("در گارد", palette.guard, palette.guardContainer, R.drawable.ic_hourglass))
            }
        })
        addView(spacer(Space.SM))
        addView(row().apply {
            flex(action("از ${config.lockHoursStart}".fa(), enabled = editable) {
                pickTime(config.lockHoursStart) { picked ->
                    applySettingsUpdate(config, config.copy(lockHoursStart = picked))
                }
            }.apply { fontFeatureSettings = "tnum" })
            addView(hSpacer(Space.SM))
            flex(action("تا ${config.lockHoursEnd}".fa(), enabled = editable) {
                pickTime(config.lockHoursEnd) { picked ->
                    applySettingsUpdate(config, config.copy(lockHoursEnd = picked))
                }
            }.apply { fontFeatureSettings = "tnum" })
        })
        addView(spacer(Space.XS))
        addView(
            hint(
                "در ساعت‌های قفل و گارد $LOCK_HOURS_GUARD_MINUTES دقیقه‌ایِ پیش از آن، تنظیمات سیستم، پلی‌استور و نصب‌کننده بسته می‌شوند و شل‌کردن قوانین قفل یا با تأخیر انجام می‌شود.".fa()
            )
        )

        addDivider(Space.MD)

        addView(
            switchRow(
                title = "رد تماس هنگام سخت‌گیری",
                subtitle = if (s.strictEnabled && config.rejectCalls) {
                    "خاموش کردن آن با تأخیر $LOOSENING_DELAY_HOURS ساعته انجام می‌شود.".fa()
                } else {
                    "تماس‌های ورودی غیراضطراری در زمان اجرای طرح سخت‌گیر یا تایمر رد می‌شوند."
                },
                on = config.rejectCalls,
                enabled = editable,
                disabledReason = lockReasonText
            ) {
                fun applyCalls() = applySettingsUpdate(config, config.copy(rejectCalls = !config.rejectCalls))
                val roles = getSystemService(RoleManager::class.java)
                val role = RoleManager.ROLE_CALL_SCREENING
                when {
                    config.rejectCalls -> applyCalls()
                    roles?.isRoleAvailable(role) != true -> alert("مدیریت تماس روی این گوشی در دسترس نیست.")
                    !roles.isRoleHeld(role) -> {
                        // Granting the role does not loosen any protection, so the request
                        // is allowed even while sensitive protection is active. Blocking
                        // it made this switch a dead end while a strict plan is enabled
                        // (0.3.8 fix). The result is applied in onActivityResult.
                        safeStartForResult(roles.createRequestRoleIntent(role), MainActivity.REQ_CALL_ROLE)
                    }
                    else -> {
                        val dlg = dialog()
                            .setMessage("تماس‌هایی که اندروید برای بررسی می‌فرستد رد می‌شوند. مخاطبان ذخیره‌شده فقط با اجازه مخاطبین قابل بررسی‌اند.")
                            .setPositiveButton("روشن کن") { _, _ -> applyCalls() }
                            .setNegativeButton("انصراف", null)
                        if (!sensitiveBlocked) {
                            dlg.setNeutralButton("اجازه مخاطبین") { _, _ ->
                                requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), 23)
                            }
                        }
                        dlg.show()
                    }
                }
            }
        )

        if (config.rejectCalls) {
            addDivider(Space.XS)
            addView(
                switchRow(
                    title = "اجازه به تماس تکراری (اضطراری)",
                    subtitle = "اگر همان شماره در کمتر از ۳ دقیقه دوباره تماس بگیرد، اجازهٔ زنگ خوردن می‌یابد.",
                    on = config.allowRepeatedCalls,
                    enabled = editable,
                    disabledReason = lockReasonText
                ) {
                    applySettingsUpdate(config, config.copy(allowRepeatedCalls = !config.allowRepeatedCalls))
                }
            )
        }

        addDivider(Space.XS)

        addView(
            switchRow(
                title = "بی‌صدا کردن اعلان پیام‌ها",
                subtitle = if (s.strictEnabled && config.muteMessages) {
                    "خاموش کردن آن با تأخیر $LOOSENING_DELAY_HOURS ساعته انجام می‌شود.".fa()
                } else {
                    "اعلان پیام‌ها را در ساعت‌های قفل، تایمر و طرح‌های انتخابی بی‌صدا می‌کند (اندروید ۱۵+)."
                },
                on = config.muteMessages,
                enabled = editable,
                disabledReason = lockReasonText
            ) {
                when {
                    !config.muteMessages && Build.VERSION.SDK_INT < 35 ->
                        alert("این قابلیت به اندروید ۱۵ یا جدیدتر نیاز دارد.")
                    !config.muteMessages && getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted != true -> {
                        if (sensitiveBlocked) alert(PolicyMessages.SENSITIVE_LOCKED_ACTION)
                        else safeStart(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                    }
                    else -> applySettingsUpdate(config, config.copy(muteMessages = !config.muteMessages))
                }
            }
        )
    }

    permissions(s)

    card {
        addView(heading("ظاهر", 20))
        addView(switchRow("تم روشن", "زمینهٔ روشن برای استفاده در طول روز", palette.light, true, null) {
            change { store.themeMode = if (palette.light) GuardStore.THEME_DARK else GuardStore.THEME_LIGHT }
        })
        addDivider(Space.XS)
        addView(switchRow("کاهش حرکت‌ها", "جابه‌جایی‌های صفحه بدون انیمیشن انجام می‌شوند.", store.reducedMotion, true, null) {
            change { store.reducedMotion = !store.reducedMotion }
        })
    }

    card {
        if (GuardRuntime.isUserUnlocked(this@settings)) {
            val prefs = getSharedPreferences("habit", Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val start = prefs.getLong("start", now)
            if (!prefs.contains("start")) prefs.edit().putLong("start", start).apply()
            val days = Duration.ofMillis(now - start).toDays().coerceAtLeast(0)
            addView(tabularLabel("$days روز از شروع مسیر".fa(), 20, palette.ink, bold = true))
            addView(progress(if (days == 0L) 0 else ((days - 1) % 7 + 1).toInt(), 7))
            addDivider(Space.MD)
        }
        addView(row().apply {
            flex(label("هایپر فوکوس", 16, palette.ink, bold = true))
            addView(statusPill("نسخهٔ ${appVersionName()}".fa(), palette.accent, palette.accentContainer))
        })
        addView(spacer(Space.XS))
        addView(
            hint(
                "با توقف برنامه، قطع دسترسی یا حذف آن ممکن است محدودیت‌ها اجرا نشوند. پاک کردن داده‌ها طرح‌ها را حذف می‌کند."
            )
        )
        addView(spacer(Space.MD))
        addView(
            action2("کپی گزارش عیب‌یابی", iconRes = R.drawable.ic_copy) { copyDiagnosticReport(s) },
            LinearLayout.LayoutParams(-1, -2)
        )
    }
}

private fun MainActivity.applySettingsUpdate(
    current: ProtectionSettings,
    next: ProtectionSettings
) {
    if (next == current) return
    if (next.lockHoursStart == next.lockHoursEnd) {
        alert(PolicyMessages.SAME_START_END)
        return
    }
    val split = Loosening.splitSettings(controller.plans, current, next)
    if (split.deferred != null) {
        val note = if (split.immediate != current) {
            ChangeNote(
                applied = "بخش سخت‌گیرانهٔ تنظیمات.",
                waiting = "بخش شل‌کنندهٔ تنظیمات."
            )
        } else null
        confirmDanger(
            title = "ثبت درخواست تغییر تنظیمات",
            message = "این تغییر بخشی از محدودیت‌ها را کاهش می‌دهد. درخواست آن ثبت شود؟",
            confirmTitle = "ثبت درخواست",
            deferred = true
        ) {
            change(note = note) { controller.updateSettings(next, current) }
        }
    } else {
        change { controller.updateSettings(next, current) }
    }
}

/**
 * Called from MainActivity.onActivityResult after the call-screening role request
 * returns: if the role is now held, turn call rejection on. Turning it on is a
 * tightening change, so it applies immediately (no 6-hour request).
 */
fun MainActivity.applyRejectCallsAfterRole() {
    val current = controller.snapshot(persistClock = false).settings
    if (!current.rejectCalls) applySettingsUpdate(current, current.copy(rejectCalls = true))
}
