package ir.night.guard

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.provider.Settings
import java.time.Duration
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import org.robolectric.shadows.ShadowSystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE)
class StrictModeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val prefs get() = app.createDeviceProtectedStorageContext()
        .getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)

    @Test fun clearingBothCacheDirectoriesPreservesPlansAndSettings() {
        val repo = GuardStore(app).repository
        val plan = Plan("books", "کتاب", PlanType.APP_LOCK, packages = setOf("example.reader"))
        repo.save(listOf(plan))
        repo.save(ProtectionSettings(true, rejectCalls = true, muteMessages = true))
        for (dir in listOf(app.cacheDir, app.createDeviceProtectedStorageContext().cacheDir)) {
            dir.resolve("temporary").writeText("cache")
            dir.listFiles()!!.forEach { assertTrue(it.deleteRecursively()) }
        }
        val reopened = GuardStore(app).repository
        assertEquals(listOf(plan), reopened.plans)
        assertEquals(repo.settings, reopened.settings)
    }

    @Test fun migrationIsIdempotentAndDoesNotIncreaseRestrictions() {
        prefs.edit().putBoolean("armed", true).putBoolean("strict_screen_lock", false)
            .putStringSet("selected", setOf("example.reader")).putLong("prayer_noon", 42).commit()
        val repo = GuardStore(app).repository
        assertEquals(2, repo.plans.size)
        assertTrue(repo.settings.masterEnabled)
        assertFalse(repo.plans.first().strict)
        assertFalse(repo.plans.last().enabled)
        assertEquals(setOf("example.reader"), repo.plans.last().packages)
        assertFalse(prefs.contains("prayer_noon"))
        assertEquals(repo.plans, GuardStore(app).repository.plans)
    }

    @Test fun migrationPreservesPause() {
        prefs.edit().putBoolean("armed", true).putLong("grace_end_sec", Long.MAX_VALUE).commit()
        assertFalse(GuardStore(app).repository.settings.masterEnabled)
    }

    @Test fun wallClockChangesAndProcessRestartPreserveDuration() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        val store = GuardStore(app)
        store.startTimer(10_000, 60)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(20))
        assertEquals(40000L, GuardStore(app).resolveTimerRemaining(20_000_000L, true))
        assertEquals(40000L, store.resolveTimerRemaining(5_000_000L, true))
        ShadowSystemClock.advanceBy(Duration.ofSeconds(40))
        assertEquals(0L, store.resolveTimerRemaining(5_040_000L, true))
        assertFalse(prefs.contains("test_lock_end_sec"))
    }

    @Test fun legacyAndRebootedTimersKeepOnlyRemainingTime() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 3)
        prefs.edit().putLong("test_lock_end_sec", 10_060L).commit()
        val store = GuardStore(app)
        assertEquals(40000L, store.resolveTimerRemaining(10_020_000L, true))
        assertEquals(40000L, store.resolveTimerRemaining(5_000_000L, true))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 4)
        val restarted = GuardStore(app)
        assertEquals(10000L, restarted.resolveTimerRemaining(5_030_000L, true))
        assertEquals(10000L, restarted.resolveTimerRemaining(10_000_000L))
    }

    @Test fun secondTimerAndProtectionChangesAreRejected() {
        val controller = PolicyCoordinator(app)
        controller.startTimer(1)
        assertThrows(IllegalStateException::class.java) { controller.startTimer(1) }
        assertThrows(IllegalStateException::class.java) { controller.savePlan(Plan("id", "نام")) }
        assertTrue(controller.snapshot().strictPhoneLockActive)
    }

    @Test fun staleEditorCannotCommitInsideGuard() {
        var now = System.currentTimeMillis()
        val controller = PolicyCoordinator(app) { now }
        val t = controller.snapshot().now.atZone(PolicyClock.zone).toLocalTime()
        val plan = Plan("id", "نام", startTime = t.plusMinutes(32), endTime = t.plusMinutes(50))
        controller.savePlan(plan)
        controller.updateSettings(ProtectionSettings(true), ProtectionSettings())
        assertTrue(controller.snapshot().canEditPlan(plan.id))
        now += 180_000
        assertEquals(PlanState.GUARD, controller.snapshot().planStates[plan.id])
        ShadowSystemClock.advanceBy(Duration.ofMinutes(3))
        assertEquals(ChangeOutcome.REQUESTED, controller.savePlan(plan.copy(enabled = false), plan))
        // The plan now has a pending loosening request, so a second change to the same plan throws.
        assertThrows(IllegalStateException::class.java) { controller.deletePlan(plan) }
        assertEquals(ChangeOutcome.REQUESTED, controller.updateSettings(ProtectionSettings(), ProtectionSettings(true)))
    }

    @Test
    fun overlayReturnsAfterCallAndExpiresWithoutWindowEventOrAlarm() {
        val service = Robolectric.buildService(FocusAccessibilityService::class.java).create().get()
        Settings.Global.putInt(service.contentResolver, Settings.Global.BOOT_COUNT, 1)
        val store = GuardRuntime.coordinator(service).store
        store.startTimer(System.currentTimeMillis() / 1000L, 60L)
        val audio = service.getSystemService(AudioManager::class.java)!!
        val windows = Shadow.extract<ShadowWindowManagerImpl>(service.getSystemService(WindowManager::class.java))
        val main = shadowOf(Looper.getMainLooper())
        shadowOf(service.getSystemService(PowerManager::class.java)!!).setIsInteractive(true)
        shadowOf(service.getSystemService(KeyguardManager::class.java)!!).setKeyguardLocked(false)
        GuardRuntime.focusService = service
        try {
            val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "example.reader"
            }
            service.onAccessibilityEvent(event)
            assertEquals(1, windows.views.size)
            service.onAccessibilityEvent(event)
            assertEquals(1, windows.views.size)
            audio.mode = AudioManager.MODE_IN_CALL
            service.refresh()
            assertTrue(windows.views.isEmpty())
            audio.mode = AudioManager.MODE_NORMAL
            main.idleFor(Duration.ofSeconds(3))
            assertEquals(1, windows.views.size)
            main.idleFor(Duration.ofSeconds(59))
            assertTrue(windows.views.isEmpty())
        } finally {
            service.onDestroy()
            GuardRuntime.policyExecutor.submit {}.get()
            main.idle()
        }
    }

    @Test fun clockJumpPreservesRunningPlanAndRecoversLocally() {
        var now = java.time.ZonedDateTime.of(2026, 12, 12, 19, 0, 0, 0, PolicyClock.zone)
            .toInstant().toEpochMilli()
        val controller = PolicyCoordinator(app) { now }
        controller.savePlan(Plan("id", "نام", startTime = java.time.LocalTime.of(18, 0),
            endTime = java.time.LocalTime.of(19, 30)))
        controller.updateSettings(ProtectionSettings(true), ProtectionSettings())
        now += 3600000
        val shifted = controller.snapshot()
        assertTrue(shifted.clockSuspect)
        assertTrue(shifted.phoneLockActive)
        assertEquals(now + 1800000, shifted.nextBoundary!!.toEpochMilli())
        ShadowSystemClock.advanceBy(Duration.ofHours(1))
        now += 3600000
        val recovered = controller.snapshot()
        assertFalse(recovered.clockSuspect)
        assertFalse(recovered.phoneLockActive)
    }

    @Test fun freshInstallAndZoneChangeDoNotActivateProtection() {
        val controller = PolicyCoordinator(app)
        val previous = java.util.TimeZone.getDefault()
        try {
            assertTrue(controller.plans.isEmpty())
            assertFalse(controller.snapshot(true).settings.masterEnabled)
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("Europe/London"))
            assertFalse(controller.snapshot(true).clockSuspect)
        } finally {
            java.util.TimeZone.setDefault(previous)
        }
    }

    @Test
    fun rebootDoesNotReportRollbackFromPreviousBootUptime() {
        val app = RuntimeEnvironment.getApplication()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 7)
        assertFalse(GuardStore(app).clockSuspect(1_000_000L))
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 8)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(10))
        val restarted = GuardStore(app)
        assertFalse(restarted.clockSuspect(1_100_000L))
        assertTrue(restarted.clockSuspect(500_000L))
    }
}
