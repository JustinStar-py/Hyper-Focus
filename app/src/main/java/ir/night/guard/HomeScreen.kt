package ir.night.guard

import android.view.Gravity
import android.widget.LinearLayout
import java.time.*

val week = List(7) { DayOfWeek.SATURDAY.plus(it.toLong()) }
val dayNames = listOf("شنبه", "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه")

fun Plan.summary() = (if (days.size == 7) "هر روز" else week.filter { it in days }
    .joinToString("، ") { dayNames[week.indexOf(it)] }) + "  ·  " +
    if (type == PlanType.PHONE_LOCK) "قفل گوشی" else "قفل ${packages.size} برنامه".fa()

fun ProtectionSnapshot.preview(): String = buildString {
    if (activePlans.isNotEmpty()) appendLine("اجرای فوری طرح " + activePlans.joinToString { it.name })
    val guards = occurrences.filter { planStates[it.plan.id] == PlanState.GUARD && it.guardStart <= now }
    if (guards.isNotEmpty()) appendLine("ورود به گارد " + guards.joinToString { it.plan.name })
    if (lockHoursActive) appendLine("اکنون در ساعت‌های قفل هستی.")
    if (GuardRuntime.focusService == null) appendLine("دسترسی‌پذیری متصل نیست و محدودیت‌ها ممکن است اجرا نشوند.")
}

fun nextPlanCountdownText(now: Instant, target: Instant): String {
    val minutes = ((Duration.between(now, target).seconds + 59) / 60).coerceAtLeast(0L)
    return "${minutes / 60} ساعت و ${minutes % 60} دقیقه دیگر".fa()
}

fun MainActivity.home(s: ProtectionSnapshot) {
    // Top screen header + live posture pill
    val (postureText, postureFg, postureBg, postureIcon) = when {
        s.failOpenProblem != null -> Quad("خطای بارگذاری", palette.danger, palette.dangerContainer, R.drawable.ic_warn)
        s.tamperLocked -> Quad("ساعت مشکوک", palette.guard, palette.guardContainer, R.drawable.ic_warn)
        s.running -> Quad("در حال تمرکز", palette.active, palette.activeContainer, R.drawable.ic_lock_sm)
        s.guardActive || s.lockHoursGuardActive -> Quad("در گارد", palette.guard, palette.guardContainer, R.drawable.ic_hourglass)
        s.settings.masterEnabled -> Quad("محافظت آماده", palette.accent, palette.accentContainer, R.drawable.ic_shield_ok)
        else -> Quad("خاموش", palette.subtle, palette.inset, null)
    }
    body.addView(row().apply {
        flex(heading("هایپر فوکوس", 26))
        addView(statusPill(postureText, postureFg, postureBg, postureIcon))
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })

    s.failOpenProblem?.let { problem ->
        banner("طرح‌ها بارگذاری نشدند و محافظت زمان‌بندی‌شده خاموش است.\n$problem", palette.danger, palette.dangerContainer)
    }
    if (s.clockSuspect) {
        banner("تغییر یا ناهماهنگی ساعت شناسایی شد. ساعت خودکار گوشی را بررسی کن.", palette.guard, palette.guardContainer)
    }

    // Hero Protection Card
    card(elevated = true) {
        val on = s.settings.masterEnabled
        val masterLock = s.settingsLockReason()
        val masterSubtitle = when {
            masterLock != null -> masterLock.describe()
            s.strictEnabled && on -> "خاموش کردن با تأخیر $LOOSENING_DELAY_HOURS ساعته انجام می‌شود.".fa()
            on -> "طرح‌های روشن طبق زمان‌بندی اجرا می‌شوند."
            else -> "برای اجرای خودکار طرح‌ها روشن کن."
        }
        addView(
            switchRow(
                title = "محافظت کلی",
                subtitle = masterSubtitle,
                on = on,
                enabled = masterLock == null,
                disabledReason = masterLock?.describe(),
                titleSize = 19
            ) {
                val next = s.settings.copy(masterEnabled = !on)
                if (on) {
                    confirmDanger(
                        title = "خاموش کردن محافظت کلی",
                        message = "اجرای همهٔ طرح‌ها متوقف شود؟",
                        confirmTitle = "خاموش کن",
                        deferred = s.strictEnabled
                    ) {
                        change { controller.updateSettings(next, s.settings) }
                    }
                } else {
                    val preview = PlanEngine.evaluate(controller.plans, next, s.now)
                    confirm(
                        preview.preview() +
                            "از شروع گارد تا پایان طرح، محافظت کلی قفل می‌شود. روشن شود؟"
                    ) {
                        change { controller.updateSettings(next, s.settings) }
                    }
                }
            }
        )
        val pendingMasterOff = s.pendingSettings().filter { it.base.masterEnabled && !it.target.masterEnabled }
        for (req in pendingMasterOff) {
            addView(pendingLine(pendingStatusText(settingsPendingWhat(req), s)) { cancelRequest(req) })
        }

        addDivider(Space.SM)

        val ready = GuardRuntime.focusService != null && exact()
        if (ready) {
            addView(row().apply {
                addView(iconView(R.drawable.ic_shield_ok, 18, palette.active))
                addView(hSpacer(Space.SM))
                flex(label("دسترسی‌پذیری و زمان‌بندی دقیق آماده‌اند", 13, palette.active, bold = true))
            })
        } else {
            addView(row().apply {
                addView(iconView(R.drawable.ic_warn, 18, palette.guard))
                addView(hSpacer(Space.SM))
                flex(label("دسترسی‌پذیری یا زمان‌بندی دقیق کامل نیست", 13, palette.guard, bold = true))
            })
            addView(spacer(Space.SM))
            addView(action("بررسی دسترسی‌ها") { select(2) }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    if (s.phoneLockActive) focus(s)

    // Upcoming Next Plan Card
    s.nextPlan?.let { next ->
        card {
            addView(row().apply {
                addView(artBadge(R.drawable.pixel_moon, 52), LinearLayout.LayoutParams(-2, -2).apply {
                    marginEnd = dp(Space.MD)
                })
                flex(column().apply {
                    addView(label(next.plan.name, 19, palette.ink, bold = true))
                    val day = dayLabel(s, next.start)
                    addView(tabularLabel("$day، ساعت ${clock(next.start)}", 15, palette.accent, bold = true))
                    val countdownLabel = label(nextPlanCountdownText(s.now, next.start), 13, palette.subtle, bold = false)
                    nextPlanCountdown = countdownLabel
                    nextPlanTarget = next.start
                    addView(countdownLabel)
                })
            })
            addView(spacer(Space.MD))
            val minutes = ((Duration.between(s.now, next.start).seconds + 59) / 60).coerceAtLeast(0L)
            val closeness = (1f - (minutes.toFloat() / (24f * 60f))).coerceIn(0.06f, 1f)
            addView(meter(closeness, palette.accent), LinearLayout.LayoutParams(-1, dp(8)))
        }
    }

    // Plans Section Header
    body.addView(spacer(Space.XS))
    body.addView(row().apply {
        flex(heading("طرح‌های من", 21))
        val newPlanLocked = s.timerActive || s.tamperLocked
        addView(action("طرح جدید", primary = true, enabled = !newPlanLocked, iconRes = R.drawable.ic_add) { openEditor(null) })
    }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })

    val allPlans = controller.plans
    if (allPlans.isEmpty()) {
        card {
            gravity = Gravity.CENTER_HORIZONTAL
            addView(
                artBadge(R.drawable.pixel_plan, 84),
                LinearLayout.LayoutParams(-2, -2).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(Space.MD)
                }
            )
            addView(label("هنوز طرحی نساخته‌ای", 18, palette.ink, bold = true).apply { gravity = Gravity.CENTER })
            addView(
                hint("برای قفل شبانهٔ گوشی یا محدودکردن برنامه‌های پرت‌کنندهٔ حواس، اولین طرحت را بساز.").apply {
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.LG) }
            )
            val newPlanLocked = s.timerActive || s.tamperLocked
            addView(
                action("ساخت اولین طرح", primary = true, enabled = !newPlanLocked, iconRes = R.drawable.ic_add) { openEditor(null) },
                LinearLayout.LayoutParams(-1, -2)
            )
        }
        return
    }

    val sorted = allPlans.sortedWith(
        compareByDescending<Plan> { s.planStates[it.id] }
            .thenBy { s.nextStarts[it.id]?.start }
    )
    val planListContainer = column()

    fun paintPlanList() {
        planListContainer.removeAllViews()
        val normQuery = PersianSearch.normalize(homePlanQuery)
        val filtered = if (normQuery.isEmpty()) {
            sorted
        } else {
            sorted.filter { p ->
                PersianSearch.rankMatch(PersianSearch.normalize(p.name), normQuery) != null
            }
        }

        if (filtered.isEmpty()) {
            planListContainer.addView(
                hint("طرحی با این نام پیدا نشد.").apply {
                    gravity = Gravity.CENTER
                    setPadding(dp(Space.LG), dp(Space.XL), dp(Space.LG), dp(Space.XL))
                }
            )
            return
        }

        val shown = filtered.take(homePlanLimit)
        shown.forEach { p ->
            val planCard = column().apply {
                val state = s.planStates[p.id]
                val isActive = state == PlanState.ACTIVE
                background = box(
                    palette.surface,
                    Radius.LG,
                    if (isActive) withAlpha(palette.active, 0x88) else palette.border
                )
                setPadding(dp(Space.LG), dp(Space.MD), dp(Space.LG), dp(Space.LG))

                val pending = s.pendingFor(p.id)
                val editLock = s.planEditLockReason(p.id, p.name)
                val canFileLooseningOnPlan = p.enabled && p.strict && s.strictEnabled && !s.tamperLocked && pending == null
                val toggleEnabled = editLock == null || canFileLooseningOnPlan
                val toggleDisabledReason = if (toggleEnabled) null else editLock?.describe()

                addView(
                    switchRow(
                        title = p.name,
                        subtitle = null,
                        on = p.enabled,
                        enabled = toggleEnabled,
                        disabledReason = toggleDisabledReason,
                        titleSize = 18
                    ) {
                        val toggled = p.copy(enabled = !p.enabled)
                        val needsDelay = Loosening.planChangeNeedsDelay(controller.plans, s.settings, p, toggled)
                        if (needsDelay) {
                            confirmDanger(
                                title = "خاموش کردن طرح",
                                message = "طرح «${p.name}» خاموش شود؟",
                                confirmTitle = "ثبت درخواست",
                                deferred = true
                            ) {
                                change { controller.savePlan(toggled, p) }
                            }
                        } else {
                            savePreview(toggled, p)
                        }
                    }
                )

                // Semantic pills row: status + strict indicator
                val (statusText, statusFg, statusBg) = when (state) {
                    PlanState.ACTIVE -> Triple("فعال", palette.active, palette.activeContainer)
                    PlanState.GUARD -> Triple("در گارد", palette.guard, palette.guardContainer)
                    PlanState.SCHEDULED -> Triple("زمان‌بندی‌شده", palette.accent, palette.accentContainer)
                    else -> Triple("خاموش", palette.subtle, palette.inset)
                }
                addView(row().apply {
                    addView(statusPill(statusText, statusFg, statusBg))
                    if (p.strict) {
                        addView(hSpacer(Space.SM))
                        addView(statusPill("سخت‌گیرانه", palette.guard, palette.guardContainer, R.drawable.ic_lock_sm))
                    }
                }, LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(Space.XS)
                    bottomMargin = dp(Space.MD)
                })

                // Tabular time range + schedule summary
                val timeRange = ("${p.startTime} تا ${p.endTime}" + if (p.endTime < p.startTime) "  ·  روز بعد" else "").fa()
                addView(tabularLabel(timeRange, 19, palette.ink, bold = true))
                addView(label(p.summary(), 13, palette.subtle, bold = false))

                if (pending != null) {
                    addView(planPendingLine(s, pending))
                } else if (editLock == null) {
                    addView(spacer(Space.MD))
                    addView(action2("ویرایش طرح") { openEditor(p) }, LinearLayout.LayoutParams(-1, -2))
                } else if (canFileLooseningOnPlan) {
                    addView(spacer(Space.SM))
                    addView(hint(editLock.describe() + " تغییرهای شل‌کننده به‌صورت درخواست $LOOSENING_DELAY_HOURS ساعته ثبت می‌شوند.".fa(), palette.guard))
                    addView(spacer(Space.SM))
                    addView(action2("ویرایش / ثبت درخواست") { openEditor(p) }, LinearLayout.LayoutParams(-1, -2))
                } else {
                    addView(spacer(Space.SM))
                    addView(row().apply {
                        addView(iconView(R.drawable.ic_lock_sm, 16, palette.guard))
                        addView(hSpacer(Space.SM))
                        flex(label(editLock.describe(), 13, palette.guard, bold = false))
                    })
                }
            }
            planListContainer.addView(
                planCard,
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) }
            )
        }

        val remainingCount = filtered.size - shown.size
        if (remainingCount > 0) {
            planListContainer.addView(action("نمایش طرح‌های بیشتر ($remainingCount باقی‌مانده)".fa()) {
                homePlanLimit += 25
                paintPlanList()
            }, LinearLayout.LayoutParams(-1, -2))
        }
    }

    if (allPlans.size > 15) {
        body.addView(field("جست‌وجو در طرح‌ها…", homePlanQuery).apply {
            watch {
                val nextQ = text.toString()
                if (nextQ != homePlanQuery) {
                    homePlanQuery = nextQ
                    paintPlanList()
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(Space.MD) })
    }

    body.addView(planListContainer)
    paintPlanList()
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
