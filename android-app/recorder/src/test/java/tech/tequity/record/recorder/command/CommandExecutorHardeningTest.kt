package tech.tequity.record.recorder.command

import android.content.Context
import android.media.MediaRecorder
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.service.RemoteControlForegroundService
import tech.tequity.record.recorder.testutil.RecordingFakeApi
import tech.tequity.record.recorder.upload.RecordingUploader

private class ConfigurableUploader(private val succeed: Boolean = true) : RecordingUploader {
    val uploads = mutableListOf<Triple<RecordingResult, String, String?>>()
    override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean {
        uploads.add(Triple(result, startCommandId, stopCommandId))
        return succeed
    }
}

private fun tempFile(): File = File.createTempFile("cmd_hardening_", ".m4a").apply { deleteOnExit() }

/**
 * Covers the final-review fixes to the command-execution boundary: the remote-control consent
 * gate (C4), broad exception handling (C5), upload outcome reporting and cleanup (I3), and
 * STOP-without-recording reporting.
 */
@RunWith(RobolectricTestRunner::class)
class CommandExecutorHardeningTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun executor(
        api: RecordingFakeApi,
        manager: RecordingManager = RecordingManager({ MediaRecorder() }, { 0L }) {},
        uploader: RecordingUploader = ConfigurableUploader(),
        armed: () -> Boolean = { true }
    ) = CommandExecutor(api, manager, uploader, outputFileFactory = ::tempFile, isRemoteControlArmed = armed)

    @Test
    fun `START is reported FAILED and nothing records when the remote-control service is not running`() = runTest {
        // Uses the real production gate; the service has not been created in this test.
        assertFalse(RemoteControlForegroundService.isRunning(context))
        val api = RecordingFakeApi()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val executor = executor(api, manager, armed = { RemoteControlForegroundService.isArmed(context) })

        executor.execute("cmd-start", "START_RECORDING")

        assertEquals(listOf("FAILED"), api.statesFor("cmd-start"))
        assertEquals(REASON_REMOTE_CONTROL_NOT_ENABLED, api.lastFor("cmd-start")?.failureReason)
        assertFalse(manager.isRecording)
    }

    @Test
    fun `unexpected exception from MediaRecorder start is reported FAILED and the recorder is released`() = runTest {
        val api = RecordingFakeApi()
        var released = false
        val brokenRecorder = object : MediaRecorder() {
            override fun start() {
                throw IllegalStateException("start failed")
            }
            override fun release() {
                released = true
                super.release()
            }
        }
        val manager = RecordingManager({ brokenRecorder }, { 0L }) {}

        executor(api, manager).execute("cmd-start", "START_RECORDING")

        assertEquals(listOf("ACKNOWLEDGED", "FAILED"), api.statesFor("cmd-start"))
        assertTrue(api.lastFor("cmd-start")?.failureReason!!.contains("start failed"))
        assertTrue("half-built MediaRecorder must be released", released)
        assertFalse(manager.isRecording)
    }

    @Test
    fun `network failure while reporting does not escape execute`() = runTest {
        val api = RecordingFakeApi().apply { updateCommandError = IOException("network down") }
        // Must not throw.
        executor(api).execute("cmd-start", "START_RECORDING")
        executor(api).execute("cmd-stop", "STOP_RECORDING")
        executor(api).execute("cmd-x", "BOGUS")
    }

    @Test
    fun `second START while already recording is reported FAILED`() = runTest {
        val api = RecordingFakeApi()
        val exec = executor(api)
        exec.execute("cmd-1", "START_RECORDING")
        exec.execute("cmd-2", "START_RECORDING")
        assertEquals("FAILED", api.lastFor("cmd-2")?.state)
        assertEquals(REASON_ALREADY_RECORDING, api.lastFor("cmd-2")?.failureReason)
    }

    @Test
    fun `STOP with nothing recording is reported FAILED not recording`() = runTest {
        val api = RecordingFakeApi()
        executor(api).execute("cmd-stop", "STOP_RECORDING")
        assertEquals(listOf("ACKNOWLEDGED", "FAILED"), api.statesFor("cmd-stop"))
        assertEquals(REASON_NOT_RECORDING, api.lastFor("cmd-stop")?.failureReason)
    }

    @Test
    fun `STOP whose upload ultimately fails is reported FAILED and the file is kept`() = runTest {
        val api = RecordingFakeApi()
        val uploader = ConfigurableUploader(succeed = false)
        val exec = executor(api, uploader = uploader)
        exec.execute("cmd-start", "START_RECORDING")
        exec.execute("cmd-stop", "STOP_RECORDING")

        assertEquals("FAILED", api.lastFor("cmd-stop")?.state)
        assertEquals(REASON_UPLOAD_FAILED, api.lastFor("cmd-stop")?.failureReason)
        assertTrue(uploader.uploads.single().first.file.exists())
    }

    @Test
    fun `STOP whose upload succeeds is reported EXECUTED and the local file is deleted`() = runTest {
        val api = RecordingFakeApi()
        val uploader = ConfigurableUploader(succeed = true)
        val exec = executor(api, uploader = uploader)
        exec.execute("cmd-start", "START_RECORDING")
        exec.execute("cmd-stop", "STOP_RECORDING")

        assertEquals("EXECUTED", api.lastFor("cmd-stop")?.state)
        val (result, startId, stopId) = uploader.uploads.single()
        assertEquals("cmd-start", startId)
        assertEquals("cmd-stop", stopId)
        assertFalse(result.file.exists())
    }

    @Test
    fun `handleDisarm stops the active recording and uploads it with the disarm reason`() = runTest {
        val api = RecordingFakeApi()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploader = ConfigurableUploader()
        val exec = executor(api, manager, uploader)
        exec.execute("cmd-start", "START_RECORDING")

        exec.handleDisarm(alreadyStopped = null, reason = "remote control disabled")

        assertFalse(manager.isRecording)
        val (result, startId, stopId) = uploader.uploads.single()
        assertEquals("remote control disabled", result.stopReason)
        assertEquals("cmd-start", startId)
        assertNull(stopId)
    }
}
