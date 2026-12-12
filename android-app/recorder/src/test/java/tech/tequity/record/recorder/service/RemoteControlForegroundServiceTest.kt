package tech.tequity.record.recorder.service

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * Verifies that [RemoteControlForegroundService.isRunning] reflects the actual, real
 * process-level running state of the service (a static flag flipped in `onCreate`/`onDestroy`)
 * rather than a cached preference: it must become true only once the service process has really
 * started, and flip back to false the moment it is torn down, exactly mirroring what happens to
 * a real process after an OS kill (no stale "enabled" readings).
 */
@RunWith(RobolectricTestRunner::class)
class RemoteControlForegroundServiceTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `isRunning reflects real service lifecycle, not a cached flag`() {
        assertFalse(RemoteControlForegroundService.isRunning(context))

        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()
        assertTrue(RemoteControlForegroundService.isRunning(context))

        controller.destroy()
        assertFalse(RemoteControlForegroundService.isRunning(context))
    }
}
