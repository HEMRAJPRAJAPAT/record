package tech.tequity.record.recorder.service

import android.app.Notification
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotificationBuilderTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `remote control notification is ongoing on the correct channel`() {
        val notification = buildRemoteControlNotification(context)
        assertEquals("remote_control", notification.channelId)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0)
    }
}
