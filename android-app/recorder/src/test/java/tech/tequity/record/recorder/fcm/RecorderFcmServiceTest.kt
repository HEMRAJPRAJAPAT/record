package tech.tequity.record.recorder.fcm

import android.media.MediaRecorder
import com.google.firebase.messaging.RemoteMessage
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import tech.tequity.record.recorder.command.CommandExecutor
import tech.tequity.record.recorder.command.CommandExecutorHolder
import tech.tequity.record.recorder.command.CommandRuntime
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.testutil.RecordingFakeApi
import tech.tequity.record.recorder.upload.RecordingUploader

/**
 * Proves the C2/C3 fixes: command execution and deduplication live in the process-wide
 * [CommandRuntime], not in the short-lived [RecorderFcmService] instance — so a command keeps
 * running after the service instance that received it is destroyed, and a redelivered push
 * arriving at a fresh service instance is still recognised as a duplicate.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class RecorderFcmServiceTest {

    @After
    fun tearDown() {
        CommandExecutorHolder.setForTesting(null)
    }

    private fun message(commandId: String, type: String): RemoteMessage =
        RemoteMessage.Builder("recorder@fcm.googleapis.com")
            .setData(mapOf("commandId" to commandId, "type" to type))
            .build()

    @Test
    fun `command completes after its service instance is destroyed, and redelivery to a new instance is deduplicated`() = runTest {
        val api = RecordingFakeApi()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploader = object : RecordingUploader {
            override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?) = true
        }
        val executor = CommandExecutor(
            api, manager, uploader,
            outputFileFactory = { File.createTempFile("fcm_test_", ".m4a").apply { deleteOnExit() } },
            isRemoteControlArmed = { true }
        )
        val runtimeScope = TestScope(StandardTestDispatcher(testScheduler))
        CommandExecutorHolder.setForTesting(CommandRuntime(executor, manager, api, scope = runtimeScope))

        // Hold the START at its first network call (the ACKNOWLEDGED report) — exactly where the
        // old per-service scope used to get cancelled.
        val gate = CompletableDeferred<Unit>()
        api.updateCommandGate = gate

        val first = Robolectric.buildService(RecorderFcmService::class.java).create()
        first.get().onMessageReceived(message("cmd-start", "START_RECORDING"))
        testScheduler.advanceUntilIdle()
        first.destroy()

        api.updateCommandGate = null
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("ACKNOWLEDGED", "EXECUTED"), api.statesFor("cmd-start"))
        assertEquals(true, manager.isRecording)

        // FCM redelivers the same push to a brand-new service instance.
        val second = Robolectric.buildService(RecorderFcmService::class.java).create()
        second.get().onMessageReceived(message("cmd-start", "START_RECORDING"))
        testScheduler.advanceUntilIdle()
        second.destroy()

        assertEquals(listOf("ACKNOWLEDGED", "EXECUTED"), api.statesFor("cmd-start"))
        manager.stop("cleanup")
    }
}
