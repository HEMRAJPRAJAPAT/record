package tech.tequity.record.recorder.recording

import android.media.MediaRecorder
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Simple controllable clock test double, mirroring the brief's `FakeClock`. */
private class FakeClock(start: Long) {
    private var time = start
    fun now(): Long = time
    fun advanceBy(deltaMs: Long) {
        time += deltaMs
    }
}

/**
 * [MediaRecorder] is a final Android framework class; under Robolectric it is shadowed so its
 * lifecycle methods (`setAudioSource`, `prepare`, `start`, `stop`, `release`, ...) are safe
 * no-ops, which lets these tests construct and drive real instances without an emulator/device.
 */
@RunWith(RobolectricTestRunner::class)
class RecordingManagerTest {

    private fun fakeMediaRecorder(): MediaRecorder = MediaRecorder()

    private fun tempFile(): File = File.createTempFile("recording_test_", ".m4a").apply { deleteOnExit() }

    @Test
    fun `recording auto-stops after the duration cap with reason duration limit reached`() {
        val fakeClock = FakeClock(start = 0L)
        var autoStopResult: RecordingResult? = null
        val manager = RecordingManager({ fakeMediaRecorder() }, fakeClock::now) { autoStopResult = it }
        manager.start(tempFile())
        fakeClock.advanceBy(MAX_RECORDING_DURATION_MS + 1_000)
        manager.checkAutoStop() // or an internal timer firing in a real impl; test drives it explicitly
        assertEquals("duration limit reached", autoStopResult?.stopReason)
    }

    @Test
    fun `manual stop before the cap reports reason command`() {
        val manager = RecordingManager({ fakeMediaRecorder() }, { 0L }) {}
        manager.start(tempFile())
        val result = manager.stop("command")
        assertEquals("command", result.stopReason)
    }

    @Test
    fun `isRecording reflects start and stop`() {
        val manager = RecordingManager({ fakeMediaRecorder() }, { 0L }) {}
        assertFalse(manager.isRecording)
        manager.start(tempFile())
        assertTrue(manager.isRecording)
        manager.stop("command")
        assertFalse(manager.isRecording)
    }

    @Test
    fun `checkAutoStop before the cap does not stop or invoke the callback`() {
        val fakeClock = FakeClock(start = 0L)
        var autoStopResult: RecordingResult? = null
        val manager = RecordingManager({ fakeMediaRecorder() }, fakeClock::now) { autoStopResult = it }
        manager.start(tempFile())
        fakeClock.advanceBy(MAX_RECORDING_DURATION_MS - 1_000)
        manager.checkAutoStop()
        assertTrue(manager.isRecording)
        assertEquals(null, autoStopResult)
    }

    @Test(expected = IOException::class)
    fun `start propagates IOException from the recorder factory`() {
        val manager = RecordingManager({ throw IOException("No space left on device") }, { 0L }) {}
        manager.start(tempFile())
    }

    @Test(expected = SecurityException::class)
    fun `start propagates SecurityException when RECORD_AUDIO was revoked`() {
        val manager = RecordingManager({ throw SecurityException("RECORD_AUDIO permission denied") }, { 0L }) {}
        manager.start(tempFile())
    }
}
