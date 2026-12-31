package ir.night.guard

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import org.junit.Assert.*
import org.junit.Test

/**
 * Pure JVM unit tests for FocusGuardStateMachine, AdaptiveTimingEstimator,
 * PersianSearch, and RepeatedCallTracker (no Robolectric / Android runtime required).
 */
class FocusGuardStateMachineTest {
    private val selfPkg = "io.github.justinstar_py.focus"
    private val unlockedDevice = GuardDeviceState(interactive = true, keyguardLocked = false, callActive = false)
    private val lockedDevice = GuardDeviceState(interactive = true, keyguardLocked = true, callActive = false)
    private val callDevice = GuardDeviceState(interactive = true, keyguardLocked = false, callActive = true)

    private fun time(hm: String): Instant = LocalDate.of(2026, 12, 12)
        .atTime(LocalTime.parse(hm)).atZone(PolicyClock.zone).toInstant()

    private fun strictPhoneContext(
        now: Instant = time("23:30"),
        extraSensitive: Set<String> = emptySet()
    ): GuardPolicyContext {
        val plan = Plan("sleep", "خواب", strict = true)
        val snap = PlanEngine.evaluate(listOf(plan), ProtectionSettings(true), now)
        return GuardPolicyContext(
            snapshot = snap,
            exemptions = setOf("com.android.dialer", "com.android.settings", "android", "com.android.systemui", selfPkg),
            extraSensitivePackages = extraSensitive,
            selfPackage = selfPkg,
            adaptiveHomeToLockMs = 300L,
            adaptiveLockRetryMs = 285L
        )
    }

    private fun appLockContext(
        now: Instant = time("18:00"),
        strict: Boolean = false
    ): GuardPolicyContext {
        val plan = Plan(
            "apps", "برنامه‌ها", PlanType.APP_LOCK,
            startTime = LocalTime.of(17, 0), endTime = LocalTime.of(20, 0),
            strict = strict, packages = setOf("com.instagram.android")
        )
        val snap = PlanEngine.evaluate(listOf(plan), ProtectionSettings(true), now)
        return GuardPolicyContext(
            snapshot = snap,
            exemptions = setOf("com.android.dialer", "android", "com.android.systemui", selfPkg),
            extraSensitivePackages = emptySet(),
            selfPackage = selfPkg
        )
    }

    @Test
    fun sensitivePackageAlwaysOverridesExemptionAndAcceleratesOnLauncher() {
        val ctx = strictPhoneContext(now = time("12:00")) // SCHEDULED strict plan => sensitiveProtectionActive=true
        assertTrue(ctx.snapshot.sensitiveProtectionActive)
        assertFalse(ctx.snapshot.strictPhoneLockActive)

        var state = GuardState()
        // 1. User opens com.android.settings (even though it's in exemptions!)
        val (s1, e1) = FocusGuardStateMachine.reduce(
            state,
            GuardEvent.WindowChanged(
                pkg = "com.android.settings", cls = "Settings", isOwnOverlay = false,
                visibleAppPackages = setOf("com.android.settings"),
                nowElapsed = 1_000L, nowWall = ctx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            ctx
        )
        state = s1
        assertTrue(e1.any { it is GuardEffect.ShowOverlay })
        assertTrue(e1.contains(GuardEffect.GoHome))
        assertTrue(e1.contains(GuardEffect.ScheduleTimer(GuardTimerId.SENSITIVE_LOCK, 300L)))
        assertNull("Stale sensitive package must be cleared", state.foregroundPackage)
        assertNull("Stale sensitive package must be cleared", state.lastRealAppPackage)
        assertTrue(state.sensitiveSequenceActive)

        // 2. Launcher arrives 85ms later -> event-driven immediate LOCK + latency sample!
        val (s2, e2) = FocusGuardStateMachine.reduce(
            state,
            GuardEvent.WindowChanged(
                pkg = "com.miui.home", cls = "Launcher", isOwnOverlay = false,
                visibleAppPackages = setOf("com.miui.home"),
                nowElapsed = 1_085L, nowWall = ctx.snapshot.now.toEpochMilli() + 85L, device = unlockedDevice
            ),
            ctx
        )
        state = s2
        assertTrue(e2.contains(GuardEffect.RecordSensitiveHomeLatency(85L)))
        assertTrue(e2.contains(GuardEffect.CancelTimer(GuardTimerId.SENSITIVE_LOCK)))
        assertTrue(e2.contains(GuardEffect.LockScreen))
        assertTrue(e2.contains(GuardEffect.ScheduleTimer(GuardTimerId.SENSITIVE_LOCK, 285L)))
        assertEquals(1, state.sensitiveAttempts)
        assertTrue("Overlay stays up until SCREEN_OFF", state.overlayVisible)

        // 3. Screen turns off 140ms later -> records lock latency, removes overlay, resets sequence!
        val (s3, e3) = FocusGuardStateMachine.reduce(state, GuardEvent.ScreenOff(nowElapsed = 1_225L), ctx)
        assertTrue(e3.contains(GuardEffect.RecordLockLatency(140L)))
        assertTrue(e3.contains(GuardEffect.RemoveOverlay))
        assertFalse(s3.sensitiveSequenceActive)
        assertFalse(s3.overlayVisible)
        assertTrue(s3.wakeRelockPending)
    }

    @Test
    fun floatingOrSplitScreenBlockedAndSensitiveWindowsAreDetected() {
        // Non-strict app lock: launcher is foreground, but Instagram is open in a HyperOS floating window!
        val appCtx = appLockContext(strict = false)
        val (s1, e1) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = "com.miui.home", cls = "Launcher", isOwnOverlay = false,
                visibleAppPackages = setOf("com.miui.home", "com.instagram.android"),
                nowElapsed = 2_000L, nowWall = appCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            appCtx
        )
        assertTrue("Floating blocked app must trigger overlay", e1.any { it is GuardEffect.ShowOverlay })
        assertTrue(s1.overlayVisible)

        // Strict plan active/scheduled: Hyper Focus is foreground, but Settings is in split-screen!
        val strictCtx = strictPhoneContext(now = time("12:00"), extraSensitive = setOf("com.oem.custominstaller"))
        val (_, e2) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = selfPkg, cls = "MainActivity", isOwnOverlay = false,
                visibleAppPackages = setOf("com.oem.custominstaller"),
                nowElapsed = 3_000L, nowWall = strictCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            strictCtx
        )
        assertTrue("Dynamic sensitive package in split-screen must trigger GO_HOME", e2.contains(GuardEffect.GoHome))
    }

    @Test
    fun strictPhoneLockRetriesAndStopsAfterMaxRetriesWhileKeepingCover() {
        val ctx = strictPhoneContext(now = time("23:30"))
        var state = GuardState()
        val (s1, e1) = FocusGuardStateMachine.reduce(
            state,
            GuardEvent.WindowChanged(
                pkg = "com.youtube", cls = "Main", isOwnOverlay = false,
                visibleAppPackages = setOf("com.youtube"),
                nowElapsed = 5_000L, nowWall = ctx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            ctx
        )
        state = s1
        assertTrue(e1.any { it is GuardEffect.ShowOverlay })
        assertTrue(e1.contains(GuardEffect.LockScreen))
        assertTrue(e1.contains(GuardEffect.ScheduleTimer(GuardTimerId.LOCK_RETRY, 285L)))

        // Exhaust all 3 retries while device refuses to lock
        for (i in 1..FocusGuardStateMachine.MAX_LOCK_RETRIES) {
            val (sn, en) = FocusGuardStateMachine.reduce(
                state,
                GuardEvent.LockRetryTick(
                    nowElapsed = 5_000L + i * 300L,
                    nowWall = ctx.snapshot.now.toEpochMilli() + i * 300L,
                    device = unlockedDevice
                ),
                ctx
            )
            state = sn
            assertTrue(en.contains(GuardEffect.LockScreen))
        }
        // 4th tick: exhausted, keeps overlay up without spamming LockScreen
        val (_, eFinal) = FocusGuardStateMachine.reduce(
            state,
            GuardEvent.LockRetryTick(
                nowElapsed = 7_000L, nowWall = ctx.snapshot.now.toEpochMilli() + 2_000L, device = unlockedDevice
            ),
            ctx
        )
        assertFalse(eFinal.contains(GuardEffect.LockScreen))
        assertTrue(eFinal.any { it is GuardEffect.ShowOverlay })
        assertTrue(eFinal.any { it is GuardEffect.LogWarn })
    }

    @Test
    fun callModeChangedImmediatelySuspendsAndResumesProtection() {
        val ctx = strictPhoneContext(now = time("23:30"))
        val (s1, _) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = "com.youtube", cls = "Main", isOwnOverlay = false,
                visibleAppPackages = setOf("com.youtube"),
                nowElapsed = 1_000L, nowWall = ctx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            ctx
        )
        assertTrue(s1.overlayVisible)

        // Incoming call starts -> overlay removed & retries cancelled
        val (s2, e2) = FocusGuardStateMachine.reduce(
            s1,
            GuardEvent.CallModeChanged(1_500L, ctx.snapshot.now.toEpochMilli() + 500L, callDevice),
            ctx
        )
        assertFalse(s2.overlayVisible)
        assertTrue(e2.contains(GuardEffect.RemoveOverlay))

        // Call ends -> CallModeChanged immediately re-locks without waiting for 2s poll!
        val (s3, e3) = FocusGuardStateMachine.reduce(
            s2,
            GuardEvent.CallModeChanged(10_000L, ctx.snapshot.now.toEpochMilli() + 9_000L, unlockedDevice),
            ctx
        )
        assertTrue(s3.overlayVisible)
        assertTrue(e3.contains(GuardEffect.LockScreen))
    }

    @Test
    fun unlockReplayWithSystemUiDoesNotBypassEnforcement() {
        val ctx = strictPhoneContext(now = time("23:30"))
        // User had YouTube open before screen off
        var state = GuardState(foregroundPackage = "com.youtube", lastRealAppPackage = "com.youtube")
        state = FocusGuardStateMachine.reduce(state, GuardEvent.ScreenOff(1_000L), ctx).first
        assertTrue(state.wakeRelockPending)

        // Screen turns on (keyguard still locked -> no overlay yet)
        val (sOn, eOn) = FocusGuardStateMachine.reduce(
            state,
            GuardEvent.ScreenOn(2_000L, ctx.snapshot.now.toEpochMilli(), lockedDevice),
            ctx
        )
        assertFalse(sOn.overlayVisible)
        assertFalse(eOn.contains(GuardEffect.LockScreen))

        // Keyguard unlocks and SystemUI emits a stale window event -> must still decide on YouTube and lock!
        val (sUnlock, eUnlock) = FocusGuardStateMachine.reduce(
            sOn,
            GuardEvent.WindowChanged(
                pkg = "com.android.systemui", cls = "StatusBar", isOwnOverlay = false,
                visibleAppPackages = emptySet(),
                nowElapsed = 2_050L, nowWall = ctx.snapshot.now.toEpochMilli() + 50L, device = unlockedDevice
            ),
            ctx
        )
        assertTrue(sUnlock.overlayVisible)
        assertTrue(eUnlock.contains(GuardEffect.LockScreen))
    }

    @Test
    fun adaptiveTimingEstimatorClampsAndTracksLatency() {
        val est = AdaptiveTimingEstimator.forHomeToLock()
        assertTrue(est.currentDelayMs() in 120L..600L)
        repeat(10) { est.record(95L) }
        val fastEstimate = est.currentDelayMs()
        assertTrue("Fast device should tune below default 300ms (got $fastEstimate)", fastEstimate < 250L)
        // Outliers > 5s are ignored
        est.record(99_000L)
        assertEquals(fastEstimate, est.currentDelayMs())
        // Slow device samples raise estimate within upper bound
        repeat(20) { est.record(480L) }
        assertTrue(est.currentDelayMs() in 450L..600L)
    }

    @Test
    fun persianSearchNormalizesArabicVariantsZwnjAndRanksMatches() {
        assertEquals("واتساپ", PersianSearch.normalize("واتس‌اپ"))
        assertEquals("کیبورد فارسی 123", PersianSearch.normalize("كيبورد فارسي ۱۲۳"))
        assertEquals("خانه", PersianSearch.normalize("خانة"))

        val wa = PersianSearch.normalize("واتس‌اپ")
        val q = PersianSearch.normalize("واتساپ")
        assertEquals(0, PersianSearch.rankMatch(wa, q))

        val tg = PersianSearch.normalize("Telegram")
        val prefixRank = PersianSearch.rankMatch(tg, PersianSearch.normalize("tel"))!!
        val subRank = PersianSearch.rankMatch(tg, PersianSearch.normalize("gram"))!!
        val fuzzyRank = PersianSearch.rankMatch(tg, PersianSearch.normalize("tlg"))!!
        assertTrue(prefixRank < subRank && subRank < fuzzyRank)
    }

    @Test
    fun repeatedCallTrackerAllowsSecondCallWithinWindowAndExpiresAfterwards() {
        val tracker = RepeatedCallTracker(windowMs = 180_000L, maxEntries = 4)
        // First call from +989121234567 -> not repeated (reject)
        assertFalse(tracker.checkAndRecord("+98 912-123-4567", 1_000L))
        // Second call within 3 minutes using local format 0912... -> normalized match -> repeated (allow!)
        assertTrue(tracker.checkAndRecord("09121234567", 120_000L))
        // Third call starts a fresh window (previous entry consumed)
        assertFalse(tracker.checkAndRecord("09121234567", 130_000L))
        // After window expires (> 3 min) -> not repeated
        assertFalse(tracker.checkAndRecord("09121234567", 400_000L))
    }

    @Test
    fun fastFaDigitConversionPreservesNonDigitsAndConvertsDigits() {
        val plain = "بدون رقم"
        assertSame("Zero-allocation fast path when no ASCII digits", plain, plain.fa())
        assertEquals("۲۳:۰۵ تا ۰۷:۴۹", "23:05 تا 07:49".fa())
    }

    @Test
    fun selfInitiatedPermissionDialogAllowedDuringStrictPhoneLockOnlyForPermissionControllers() {
        val baseCtx = strictPhoneContext(now = time("23:30"))
        val permControllers = PolicyCoordinator.DEFAULT_PERMISSION_CONTROLLER_PACKAGES

        val allowedCtx = baseCtx.copy(
            selfSystemDialogActive = true,
            permissionControllerPackages = permControllers
        )
        // RoleManager / runtime permission dialogs stay open during active strict phone lock (both GMS & MIUI)
        for (pkg in listOf("com.google.android.permissioncontroller", "com.lbe.security.miui")) {
            val (s, effects) = FocusGuardStateMachine.reduce(
                GuardState(),
                GuardEvent.WindowChanged(
                    pkg = pkg, cls = "GrantPermissionsActivity", isOwnOverlay = false,
                    visibleAppPackages = setOf(pkg),
                    nowElapsed = 1_000L, nowWall = allowedCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
                ),
                allowedCtx
            )
            assertFalse("Self dialog $pkg must not show overlay", s.overlayVisible)
            assertFalse("Self dialog $pkg must not lock screen", effects.contains(GuardEffect.LockScreen))
            assertFalse("Self dialog $pkg must not GO_HOME", effects.contains(GuardEffect.GoHome))
        }

        // Settings and non-exempt apps are STILL blocked even while selfSystemDialogActive is true!
        val (_, settingsEffects) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = "com.android.settings", cls = "Settings", isOwnOverlay = false,
                visibleAppPackages = setOf("com.android.settings"),
                nowElapsed = 1_100L, nowWall = allowedCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            allowedCtx
        )
        assertTrue(settingsEffects.contains(GuardEffect.GoHome))

        // Once selfSystemDialogActive ends, com.lbe.security.miui is blocked again and permissioncontroller locks!
        val closedCtx = baseCtx.copy(
            selfSystemDialogActive = false,
            permissionControllerPackages = permControllers
        )
        val (_, miuiEffects) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = "com.lbe.security.miui", cls = "PermManager", isOwnOverlay = false,
                visibleAppPackages = setOf("com.lbe.security.miui"),
                nowElapsed = 2_000L, nowWall = closedCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            closedCtx
        )
        assertTrue(miuiEffects.contains(GuardEffect.GoHome))

        val (_, permLockEffects) = FocusGuardStateMachine.reduce(
            GuardState(),
            GuardEvent.WindowChanged(
                pkg = "com.google.android.permissioncontroller", cls = "Role", isOwnOverlay = false,
                visibleAppPackages = setOf("com.google.android.permissioncontroller"),
                nowElapsed = 2_500L, nowWall = closedCtx.snapshot.now.toEpochMilli(), device = unlockedDevice
            ),
            closedCtx
        )
        assertTrue(permLockEffects.contains(GuardEffect.LockScreen))
    }

    @Test
    fun editorDraftIssuesCatchesEqualStartAndEndTime() {
        val draft = EditorDraft.fresh(null).apply {
            name = "طرح تست"
            end = start
        }
        assertTrue(PolicyMessages.SAME_START_END in draft.issues())
    }
}
