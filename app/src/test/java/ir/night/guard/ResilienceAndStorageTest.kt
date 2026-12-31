package ir.night.guard

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.LocalTime
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

/**
 * Robolectric regression tests covering:
 *  - HomeScreen crash fix when clockSuspect=true with an OFF plan (bug الف۱)
 *  - CRC32-verified AtomicFile corruption detection & automatic backup recovery (ز۴)
 *  - PlanRepository.applyDue & DelayDeadline across reboot + network time drift (د۴)
 *  - DiagnosticLog bounded 50-entry ring buffer persistence (ز۴)
 *  - FocusForegroundService startForeground contract when session already ended (الف۶)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE)
class ResilienceAndStorageTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val de get() = app.createDeviceProtectedStorageContext()
    private val prefs get() = de.getSharedPreferences("policy_metadata", Context.MODE_PRIVATE)

    @Before
    fun resetRuntimeBefore() {
        GuardRuntime.resetForTests()
    }

    @After
    fun resetRuntimeAfter() {
        GuardRuntime.resetForTests()
    }

    @Test
    fun homeScreenDoesNotCrashWhenClockSuspectWithOffPlan() {
        val host = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = host.get()
        activity.store.acknowledgeIntro()
        val offPlan = Plan("disabled-plan", "طرح خاموش", enabled = false, strict = false)
        activity.controller.savePlan(offPlan)
        activity.controller.updateSettings(ProtectionSettings(masterEnabled = true), ProtectionSettings())

        // Force clockSuspect=true via a 1-hour backward jump from the checkpoint written by savePlan/updateSettings.
        val now = System.currentTimeMillis()
        assertTrue(activity.store.clockSuspect(now - 3_600_000L, persistCheckpoint = true))

        val snap = activity.controller.snapshot()
        assertTrue(snap.tamperLocked)
        assertFalse(snap.canEditPlan(offPlan.id))
        assertEquals(LockReason.TamperLocked, snap.planEditLockReason(offPlan.id, offPlan.name))

        // Previously threw NoSuchElementException in HomeScreen.kt:77!
        try {
            host.start().resume()
            assertTrue(activity.body.childCount > 1)
        } finally {
            host.pause().stop().destroy()
            GuardRuntime.policyExecutor.submit {}.get()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun atomicFileDetectsCrc32CorruptionAndRestoresFromBackup() {
        val dir = File(de.filesDir, "crc_test_${System.nanoTime()}")
        val repo = PlanRepository(prefs, dir)
        val plan1 = Plan("p1", "طرح اول", startTime = LocalTime.of(22, 0), endTime = LocalTime.of(6, 0))
        val plan2 = Plan("p2", "طرح دوم", startTime = LocalTime.of(23, 0), endTime = LocalTime.of(5, 0))
        repo.save(listOf(plan1))
        repo.save(listOf(plan2)) // copies plan1 envelope into policy_state.backup.json

        val primaryFile = File(dir, "policy_state.json")
        assertTrue(primaryFile.exists())
        // Flip characters in the primary payload so CRC32 fails explicitly!
        val original = primaryFile.readText(StandardCharsets.UTF_8)
        val tampered = original.replace("طرح دوم", "طرح خراب")
        assertNotEquals(original, tampered)
        primaryFile.writeText(tampered, StandardCharsets.UTF_8)

        val recovered = PlanRepository(prefs, dir)
        assertEquals(listOf(plan1), recovered.plans)
        assertNotNull(recovered.loadProblem)
        assertTrue(
            "Expected CRC32 diagnostic in loadProblem: ${recovered.loadProblem}",
            recovered.loadProblem!!.contains("CRC32")
        )
    }

    @Test
    fun applyDueWaitsForDeadlineAndOpenWindowAndDropsStaleRequests() {
        val dir = File(de.filesDir, "pending_test_${System.nanoTime()}")
        val repo = PlanRepository(prefs, dir)
        val plan = Plan("sleep", "خواب", strict = true)
        repo.save(listOf(plan))
        repo.save(ProtectionSettings(masterEnabled = true))

        val t0 = DelayClock(wallMs = 10_000_000L, elapsedMs = 1_000L, boot = 5, suspect = false)
        repo.requestPlanChange(plan, plan.copy(enabled = false), t0)
        assertEquals(1, repo.pending.size)

        // Same boot, wall clock jumped forward 10 hours, elapsed only +1 min -> NOT due!
        val fakeWallJump = DelayClock(
            wallMs = t0.wallMs + 10 * 3_600_000L,
            elapsedMs = t0.elapsedMs + 60_000L,
            boot = 5,
            suspect = true
        )
        assertTrue(repo.applyDue(fakeWallJump, windowOpen = true).applied.isEmpty())
        assertEquals(1, repo.pending.size)

        // Same boot, elapsed passed 6h, but window is closed (inside guard/active) -> still waiting!
        val dueClock = DelayClock(
            wallMs = t0.wallMs + LOOSENING_DELAY_MS,
            elapsedMs = t0.elapsedMs + LOOSENING_DELAY_MS,
            boot = 5,
            suspect = false
        )
        assertTrue(repo.applyDue(dueClock, windowOpen = false).applied.isEmpty())
        assertEquals(1, repo.pending.size)

        // Window opens -> applies atomically!
        val result = repo.applyDue(dueClock, windowOpen = true)
        assertEquals(1, result.applied.size)
        assertTrue(repo.pending.isEmpty())
        assertFalse(repo.plans.first().enabled)

        // Reboot with suspect clock -> DelayDeadline stays fail-closed!
        val strictPlan = plan.copy(enabled = true)
        repo.save(listOf(strictPlan))
        repo.requestPlanChange(strictPlan, null, t0)
        val rebootSuspect = DelayClock(
            wallMs = t0.wallMs + LOOSENING_DELAY_MS + 60_000L,
            elapsedMs = 500L,
            boot = 6,
            suspect = true
        )
        assertFalse(repo.pending.first().deadline.isDue(rebootSuspect))
    }

    @Test
    fun networkClockDriftMarksClockSuspectEvenAfterReboot() {
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 12)
        // Simulate a 6-hour wall-vs-network clock discrepancy (e.g. forward date jump + reboot)
        val store = GuardStore(app, networkTimeDeltaMs = { 6L * 3_600_000L })
        assertTrue(store.clockSuspect(2_000_000L, persistCheckpoint = true))
        val delayClock = store.delayClock(2_000_000L, suspect = true)
        val oldDeadline = DelayDeadline(
            dueWall = 1_500_000L, dueElapsed = 9_999_999L, createdElapsed = 100L, boot = 11, delayMs = LOOSENING_DELAY_MS
        )
        assertFalse("Suspect clock from network drift must fail closed post-reboot", oldDeadline.isDue(delayClock))
    }

    @Test
    fun diagnosticRingBufferCapsAt50AndPersists() {
        val file = File(de.filesDir, "diag_test_${System.nanoTime()}.json")
        val log = DiagnosticLog(file)
        for (i in 1..70) {
            log.record("I", "test", "msg-$i", wallMs = 1_700_000_000_000L + i * 1000L, elapsedMs = i.toLong(), persist = i == 70)
        }
        val reloaded = DiagnosticLog(file)
        val events = reloaded.snapshot()
        assertEquals(DiagnosticLog.CAPACITY, events.size)
        assertEquals("msg-21", events.first().message)
        assertEquals("msg-70", events.last().message)
        val report = reloaded.formatReport("0.3.7-beta", listOf("testHeader=ok"))
        assertTrue(report.contains("events=50/50"))
        assertTrue(report.contains("msg-70"))
    }

    @Test
    fun foregroundServiceCallsStartForegroundBeforeStoppingWhenIdle() {
        val controller = Robolectric.buildService(FocusForegroundService::class.java).create()
        val service = controller.get()
        // No active plan or timer -> snapshot.running is false, yet onStartCommand must NOT crash
        // and must enter foreground before calling stopForeground/stopSelf.
        val result = service.onStartCommand(Intent(app, FocusForegroundService::class.java), 0, 1)
        assertEquals(android.app.Service.START_NOT_STICKY, result)
        assertTrue(shadowOf(service).isForegroundStopped)
        assertTrue(shadowOf(service).isStoppedBySelf)
        ShadowSystemClock.advanceBy(Duration.ofSeconds(1))
    }

    @Test
    fun onActivityResultBeforeOnResumeDoesNotCrash() {
        val host = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = host.get()
        activity.store.acknowledgeIntro()
        GuardRuntime.beginSelfSystemDialog()
        try {
            // Simulates returning from RoleManager dialog after Activity recreation (before onResume).
            @Suppress("DEPRECATION")
            activity.onActivityResult(MainActivity.REQ_CALL_ROLE, android.app.Activity.RESULT_CANCELED, null)
            assertFalse("Self dialog window must be cleared on result", GuardRuntime.isSelfSystemDialogActive())
            host.start().resume()
            assertTrue(activity.body.childCount > 0)
        } finally {
            host.pause().stop().destroy()
            GuardRuntime.policyExecutor.submit {}.get()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
