package tech.tequity.record.recorder.recording

import android.media.MediaRecorder
import java.io.File
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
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
@OptIn(ExperimentalCoroutinesApi::class)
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
        assertEquals("command", result?.stopReason)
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
        manager.stop("command") // cleanup: cancels the periodic auto-stop driver started by start()
    }

    /**
     * End-to-end proof that the cap really auto-stops a recording on its own in production,
     * not just that [RecordingManager.checkAutoStop] is correct in isolation: nobody calls
     * `checkAutoStop()` here. Instead, `start()`'s own periodic driver (launched on the test's
     * [kotlinx.coroutines.test.TestScope], so its `delay()` calls advance on virtual time, exactly
     * like `HeartbeatSchedulerTest` proves `HeartbeatScheduler`'s own periodic logic) is the only
     * thing that invokes it.
     */
    @Test
    fun `the periodic driver started by start auto-stops a recording on its own past the cap`() = runTest {
        val fakeClock = FakeClock(start = 0L)
        var autoStopResult: RecordingResult? = null
        val manager = RecordingManager(
            recorderFactory = { fakeMediaRecorder() },
            clock = fakeClock::now,
            onAutoStop = { autoStopResult = it },
            scope = this,
            autoStopPollIntervalMs = 1_000
        )

        manager.start(tempFile())
        assertEquals(null, autoStopResult) // not auto-stopped yet, cap not reached

        // Simulate 2+ hours of wall-clock recording time having elapsed...
        fakeClock.advanceBy(MAX_RECORDING_DURATION_MS + 1_000)
        // ...then let the periodic driver's own delay() cycles run (virtual time, no real sleep)
        // so it notices on its own, with nothing external calling checkAutoStop().
        advanceTimeBy(2_000)

        assertEquals("duration limit reached", autoStopResult?.stopReason)
        assertFalse(manager.isRecording)
    }

    /**
     * Regression test for a race between a manual `stop()` (e.g. a `STOP_RECORDING` command
     * handled on one thread) and the periodic driver's `checkAutoStop()` (running on another
     * thread) landing at the same instant, right at the duration-cap boundary. Without the
     * `synchronized` critical section in `RecordingManager`, both could observe the recording as
     * still active and both "win" — double-stopping/double-releasing the same `MediaRecorder` and
     * double-reporting the outcome. Forces real, two-thread contention via a `CyclicBarrier` (no
     * coroutine virtual time here — this specifically needs genuine concurrent execution) and
     * repeats it many times to make a race window, if reintroduced, very likely to be hit.
     *
     * Asserts the invariant that must hold regardless of which side wins: exactly one of
     * {manual `stop()` returning non-null, `onAutoStop` firing} happens — never both, never
     * neither — and the recording always ends up fully stopped.
     */
    @Test
    fun `concurrent manual stop and the auto-stop driver cannot both win the race`() {
        repeat(30) {
            val fakeClock = FakeClock(start = 0L)
            var autoStopFiredCount = 0
            val manager = RecordingManager(
                recorderFactory = { fakeMediaRecorder() },
                clock = fakeClock::now,
                onAutoStop = { autoStopFiredCount++ }
            )
            manager.start(tempFile())
            fakeClock.advanceBy(MAX_RECORDING_DURATION_MS + 1_000) // cap already exceeded

            val barrier = java.util.concurrent.CyclicBarrier(2)
            val manualResultRef = java.util.concurrent.atomic.AtomicReference<RecordingResult?>(null)

            val manualStopThread = Thread {
                barrier.await()
                manualResultRef.set(manager.stop("command"))
            }
            val autoStopThread = Thread {
                barrier.await()
                manager.checkAutoStop()
            }

            manualStopThread.start()
            autoStopThread.start()
            manualStopThread.join()
            autoStopThread.join()

            val manualWon = manualResultRef.get() != null
            val autoWon = autoStopFiredCount == 1
            assertTrue(
                "exactly one of manual stop / auto-stop should win the race, got manualWon=$manualWon autoWon=$autoWon",
                manualWon != autoWon // boolean xor
            )
            assertTrue("autoStopFiredCount should never exceed 1", autoStopFiredCount <= 1)
            assertFalse(manager.isRecording)
        }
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
