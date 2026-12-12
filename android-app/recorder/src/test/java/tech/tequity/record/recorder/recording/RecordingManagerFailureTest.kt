package tech.tequity.record.recorder.recording

import android.media.MediaRecorder
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Covers C5's MediaRecorder failure handling and I7's recording-state callback. */
@RunWith(RobolectricTestRunner::class)
class RecordingManagerFailureTest {

    private fun tempFile(): File = File.createTempFile("rm_failure_", ".m4a").apply { deleteOnExit() }

    @Test
    fun `a failing prepare releases the recorder and leaves the manager idle`() {
        var released = false
        val recorder = object : MediaRecorder() {
            override fun prepare() {
                throw java.io.IOException("No space left on device")
            }
            override fun release() {
                released = true
                super.release()
            }
        }
        val manager = RecordingManager({ recorder }, { 0L }) {}
        try {
            manager.start(tempFile())
            fail("expected IOException")
        } catch (expected: java.io.IOException) {
        }
        assertTrue(released)
        assertFalse(manager.isRecording)
    }

    @Test
    fun `a failing MediaRecorder stop still releases and clears state, then propagates`() {
        var released = false
        val recorder = object : MediaRecorder() {
            override fun stop() {
                throw RuntimeException("stop failed")
            }
            override fun release() {
                released = true
                super.release()
            }
        }
        val states = mutableListOf<Boolean>()
        val manager = RecordingManager(
            recorderFactory = { recorder },
            clock = { 0L },
            onRecordingStateChanged = { states.add(it) },
            onAutoStop = {}
        )
        manager.start(tempFile())
        try {
            manager.stop("command")
            fail("expected RuntimeException")
        } catch (expected: RuntimeException) {
        }
        assertTrue(released)
        assertFalse(manager.isRecording)
        assertEquals(listOf(true, false), states)
    }

    @Test
    fun `recording state changes are reported on start and stop`() {
        val states = mutableListOf<Boolean>()
        val manager = RecordingManager(
            recorderFactory = { MediaRecorder() },
            clock = { 0L },
            onRecordingStateChanged = { states.add(it) },
            onAutoStop = {}
        )
        manager.start(tempFile())
        manager.stop("command")
        assertEquals(listOf(true, false), states)
    }
}
