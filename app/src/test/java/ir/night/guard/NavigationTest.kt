package ir.night.guard

import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 35], manifest = Config.NONE)
class NavigationTest {
    @Test fun internalSettingsAndBackDoNotStopTimer() {
        val host = Robolectric.buildActivity(MainActivity::class.java).create()
        val activity = host.get()
        activity.store.acknowledgeIntro()
        activity.controller.startTimer(5)
        host.start().resume()
        try {
            activity.store.themeMode = GuardStore.THEME_LIGHT
            activity.select(2)
            assertTrue(activity.palette.light)
            assertTrue(activity.body.childCount > 1)
            activity.select(1)
            assertNotNull(activity.countdown)
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            @Suppress("DEPRECATION")
            activity.onBackPressed()
            assertFalse(activity.isFinishing)
            assertTrue(activity.controller.snapshot().timerActive)
        } finally {
            host.pause().stop().destroy()
            GuardRuntime.policyExecutor.submit {}.get()
            shadowOf(Looper.getMainLooper()).idle()
            GuardRuntime.resetForTests()
        }
    }
}
