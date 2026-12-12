package tech.tequity.record.recorder.command

import android.media.MediaRecorder
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.testutil.RecordingFakeApi
import tech.tequity.record.recorder.upload.RecordingUploader

/** Covers [CommandRuntime]'s serialization (I2) and dedup (C3). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CommandRuntimeTest {

    private fun runtime(api: RecordingFakeApi, scope: TestScope): Pair<CommandRuntime, RecordingManager> {
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploader = object : RecordingUploader {
            override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?) = true
        }
        val executor = CommandExecutor(
            api, manager, uploader,
            outputFileFactory = { File.createTempFile("runtime_test_", ".m4a").apply { deleteOnExit() } },
            isRemoteControlArmed = { true }
        )
        return CommandRuntime(executor, manager, api, scope = scope) to manager
    }

    @Test
    fun `a STOP never runs while a START is still in flight`() = runTest {
        val api = RecordingFakeApi()
        val runtimeScope = TestScope(StandardTestDispatcher(testScheduler))
        val (runtime, _) = runtime(api, runtimeScope)

        val gate = CompletableDeferred<Unit>()
        api.updateCommandGate = gate // START blocks on its ACKNOWLEDGED report
        runtime.dispatch("cmd-start", "START_RECORDING")
        runtime.dispatch("cmd-stop", "STOP_RECORDING")
        testScheduler.advanceUntilIdle()
        assertEquals(emptyList<String>(), api.statesFor("cmd-stop"))

        api.updateCommandGate = null
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()

        // The STOP observed the recording the START began (not "not recording"), proving order.
        assertEquals(listOf("ACKNOWLEDGED", "EXECUTED"), api.statesFor("cmd-start"))
        assertEquals(listOf("ACKNOWLEDGED", "EXECUTED"), api.statesFor("cmd-stop"))
    }

    @Test
    fun `a duplicate command id is dropped`() = runTest {
        val api = RecordingFakeApi()
        val runtimeScope = TestScope(StandardTestDispatcher(testScheduler))
        val (runtime, _) = runtime(api, runtimeScope)

        runtime.dispatch("cmd-x", "BOGUS")
        assertNull(runtime.dispatch("cmd-x", "BOGUS"))
        testScheduler.advanceUntilIdle()

        assertEquals(listOf("FAILED"), api.statesFor("cmd-x"))
    }
}
