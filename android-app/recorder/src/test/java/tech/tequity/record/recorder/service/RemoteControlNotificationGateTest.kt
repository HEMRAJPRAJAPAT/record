package tech.tequity.record.recorder.service

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Drives [RemoteControlNotificationGate.notificationsVisible] through each OS state that can hide
 * the mandatory notification, on both sides of the API 33 POST_NOTIFICATIONS split (I1).
 */
@RunWith(RobolectricTestRunner::class)
class RemoteControlNotificationGateTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Test
    @Config(sdk = [34])
    fun `API 33+ - visible only once POST_NOTIFICATIONS is granted`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(RemoteControlNotificationGate.notificationsVisible(app))

        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(RemoteControlNotificationGate.notificationsVisible(app))
    }

    @Test
    @Config(sdk = [32])
    fun `pre-33 - no runtime permission needed, visible by default`() {
        assertTrue(RemoteControlNotificationGate.notificationsVisible(app))
    }

    @Test
    @Config(sdk = [32])
    fun `pre-33 - hidden when the user turned off the app's notifications`() {
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(RemoteControlNotificationGate.notificationsVisible(app))
    }

    @Test
    @Config(sdk = [34])
    fun `API 33+ - hidden when app notifications are off even with the permission granted`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(RemoteControlNotificationGate.notificationsVisible(app))
    }

    @Test
    @Config(sdk = [34])
    fun `hidden when the remote_control channel is blocked`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(
            NotificationChannel(REMOTE_CONTROL_CHANNEL_ID, "Remote control", NotificationManager.IMPORTANCE_NONE)
        )
        assertFalse(RemoteControlNotificationGate.notificationsVisible(app))
    }

    @Test
    @Config(sdk = [34])
    fun `visible with a normally configured remote_control channel`() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        manager.createNotificationChannel(
            NotificationChannel(REMOTE_CONTROL_CHANNEL_ID, "Remote control", NotificationManager.IMPORTANCE_LOW)
        )
        assertTrue(RemoteControlNotificationGate.notificationsVisible(app))
    }
}
