package tech.tequity.record.recorder.service

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import tech.tequity.record.recorder.R
import tech.tequity.record.recorder.command.CommandExecutor
import tech.tequity.record.recorder.command.CommandExecutorHolder
import tech.tequity.record.recorder.command.CommandRuntime
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.testutil.RecordingFakeApi
import tech.tequity.record.recorder.upload.RecordingUploader

/**
 * Verifies [RemoteControlForegroundService]'s running state, its notification-visibility arming
 * rules (I1), that tearing it down stops any active recording (C4), its non-sticky restart
 * policy (I6) and its idle-vs-recording notification content (I7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RemoteControlForegroundServiceTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val context: Context = app
    private val notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Before
    fun grantNotifications() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
    }

    @After
    fun tearDown() {
        CommandExecutorHolder.setForTesting(null)
    }

    @Test
    fun `isRunning reflects real service lifecycle, not a cached flag`() {
        assertFalse(RemoteControlForegroundService.isRunning(context))

        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()
        assertTrue(RemoteControlForegroundService.isRunning(context))

        controller.destroy()
        assertFalse(RemoteControlForegroundService.isRunning(context))
    }

    @Test
    fun `refuses to arm and stops itself when notifications are not visible`() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()

        assertFalse(RemoteControlForegroundService.isRunning(context))
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun `heartbeat tick disarms once the notification channel is blocked`() {
        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()
        assertTrue(controller.get().onHeartbeatTick())

        // Simulate the user blocking the "Remote control" channel in system settings.
        notificationManager.deleteNotificationChannel(REMOTE_CONTROL_CHANNEL_ID)
        notificationManager.createNotificationChannel(
            NotificationChannel(REMOTE_CONTROL_CHANNEL_ID, "Remote control", NotificationManager.IMPORTANCE_NONE)
        )

        assertFalse(controller.get().onHeartbeatTick())
        assertFalse(RemoteControlForegroundService.isRunning(context))
        assertTrue(shadowOf(controller.get()).isStoppedBySelf)
        controller.destroy()
    }

    @Test
    fun `is not sticky`() {
        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()
        assertEquals(Service.START_NOT_STICKY, controller.get().onStartCommand(null, 0, 1))
        controller.destroy()
    }

    @Test
    fun `destroying the service stops and reports an active recording`() = runTest {
        val api = RecordingFakeApi()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploads = mutableListOf<RecordingResult>()
        val uploader = object : RecordingUploader {
            override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean {
                uploads.add(result)
                return true
            }
        }
        val executor = CommandExecutor(
            api, manager, uploader,
            outputFileFactory = { File.createTempFile("svc_test_", ".m4a").apply { deleteOnExit() } },
            isRemoteControlArmed = { RemoteControlForegroundService.isArmed(context) }
        )
        val runtime = CommandRuntime(executor, manager, api, scope = TestScope(StandardTestDispatcher(testScheduler)))
        CommandExecutorHolder.setForTesting(runtime)

        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()
        runtime.dispatch("cmd-start", "START_RECORDING")
        testScheduler.advanceUntilIdle()
        assertTrue(manager.isRecording)

        controller.destroy()
        // The microphone is cut synchronously at disarm time...
        assertFalse(manager.isRecording)
        testScheduler.advanceUntilIdle()
        // ...and the recording is then uploaded with the disarm reason.
        assertEquals(STOP_REASON_REMOTE_CONTROL_DISABLED, uploads.single().stopReason)

        // And a START arriving after disarm is refused.
        runtime.dispatch("cmd-start-2", "START_RECORDING")
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("FAILED"), api.statesFor("cmd-start-2"))
        assertFalse(manager.isRecording)
    }

    @Test
    fun `notification content distinguishes armed-idle from recording`() {
        val idle = buildRemoteControlNotification(context, recording = false)
        val recording = buildRemoteControlNotification(context, recording = true)
        assertEquals(
            context.getString(R.string.remote_control_notification_title),
            shadowOf(idle).contentTitle
        )
        assertEquals(
            context.getString(R.string.remote_control_notification_recording_title),
            shadowOf(recording).contentTitle
        )
    }

    @Test
    fun `updateRecordingState updates the ongoing notification in place`() {
        val controller = Robolectric.buildService(RemoteControlForegroundService::class.java).create()

        RemoteControlForegroundService.updateRecordingState(context, recording = true)

        val shown = shadowOf(notificationManager).allNotifications
            .single { it.channelId == REMOTE_CONTROL_CHANNEL_ID }
        assertEquals(
            context.getString(R.string.remote_control_notification_recording_title),
            shadowOf(shown).contentTitle
        )
        controller.destroy()
    }
}
