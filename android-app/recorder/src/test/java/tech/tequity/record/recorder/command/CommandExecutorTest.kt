package tech.tequity.record.recorder.command

import android.media.MediaRecorder
import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.Response
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.ClaimPairingRequest
import tech.tequity.record.common.network.CommandCreatedDto
import tech.tequity.record.common.network.CommandDto
import tech.tequity.record.common.network.CommandUpdateRequest
import tech.tequity.record.common.network.CreateCommandRequest
import tech.tequity.record.common.network.DeviceRegistration
import tech.tequity.record.common.network.FcmTokenRequest
import tech.tequity.record.common.network.HeartbeatRequest
import tech.tequity.record.common.network.PairingCodeResponse
import tech.tequity.record.common.network.PairingInfo
import tech.tequity.record.common.network.RecordingCreatedDto
import tech.tequity.record.common.network.RecordingDto
import tech.tequity.record.common.network.RegisterRequest
import tech.tequity.record.recorder.recording.MAX_RECORDING_DURATION_MS
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.upload.RecordingUploader

/**
 * Fake [ApiService] test double that records the most recent `updateCommand` call. Every other
 * endpoint is unused by these tests and throws if accidentally invoked.
 */
private class FakeApiService : ApiService {
    var lastUpdateCommandRequest: CommandUpdateRequest? = null
        private set

    override suspend fun registerDevice(body: RegisterRequest): DeviceRegistration =
        throw NotImplementedError("registerDevice not used in these tests")

    override suspend fun heartbeat(body: HeartbeatRequest): Response<Unit> =
        throw NotImplementedError("heartbeat not used in these tests")

    override suspend fun updateFcmToken(body: FcmTokenRequest): Response<Unit> =
        throw NotImplementedError("updateFcmToken not used in these tests")

    override suspend fun startPairing(): PairingCodeResponse =
        throw NotImplementedError("startPairing not used in these tests")

    override suspend fun claimPairing(body: ClaimPairingRequest): PairingInfo =
        throw NotImplementedError("claimPairing not used in these tests")

    override suspend fun getMyPairing(): PairingInfo =
        throw NotImplementedError("getMyPairing not used in these tests")

    override suspend fun createCommand(body: CreateCommandRequest): CommandCreatedDto =
        throw NotImplementedError("createCommand not used in these tests")

    override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto {
        lastUpdateCommandRequest = body
        return CommandDto(id, "UNKNOWN", body.state, "2026-12-11T00:00:00Z", body.failureReason)
    }

    override suspend fun getCommand(id: String): CommandDto =
        throw NotImplementedError("getCommand not used in these tests")

    override suspend fun uploadRecording(
        file: MultipartBody.Part,
        startCommandId: RequestBody,
        stopCommandId: RequestBody?,
        durationSeconds: RequestBody,
        stopReason: RequestBody
    ): RecordingCreatedDto = throw NotImplementedError("uploadRecording not used in these tests")

    override suspend fun listRecordings(): List<RecordingDto> =
        throw NotImplementedError("listRecordings not used in these tests")

    override suspend fun downloadRecording(id: String): Response<ResponseBody> =
        throw NotImplementedError("downloadRecording not used in these tests")
}

/** Minimal fake of the Task 6 [RecordingUploader] seam, just enough to drive these tests. */
private class FakeUploader : RecordingUploader {
    var uploadCallCount = 0
        private set
    var lastResult: RecordingResult? = null
        private set

    override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean {
        uploadCallCount++
        lastResult = result
        return true
    }
}

private fun fakeRecordingManager(): RecordingManager =
    RecordingManager(recorderFactory = { throw IOException("unused") }, clock = { 0L }, onAutoStop = {})

@RunWith(RobolectricTestRunner::class)
class CommandExecutorTest {

    @Test
    fun `executor reports FAILED with a storage-related reason when start throws`() = runTest {
        val fakeApi = FakeApiService()
        val failingManager = RecordingManager({ throw IOException("No space left on device") }, { 0L }) {}
        val executor = CommandExecutor(fakeApi, failingManager, FakeUploader(), isRemoteControlArmed = { true })
        executor.execute("cmd-1", "START_RECORDING")
        assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
        assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("space") == true)
    }

    @Test
    fun `executor reports FAILED with a permission-related reason when RECORD_AUDIO was revoked`() = runTest {
        val fakeApi = FakeApiService()
        val permissionDeniedManager = RecordingManager({ throw SecurityException("RECORD_AUDIO permission denied") }, { 0L }) {}
        val executor = CommandExecutor(fakeApi, permissionDeniedManager, FakeUploader(), isRemoteControlArmed = { true })
        executor.execute("cmd-3", "START_RECORDING")
        assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
        assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("permission", ignoreCase = true) == true)
    }

    @Test
    fun `executor reports FAILED for an unknown command type`() = runTest {
        val fakeApi = FakeApiService()
        val executor = CommandExecutor(fakeApi, fakeRecordingManager(), FakeUploader(), isRemoteControlArmed = { true })
        executor.execute("cmd-2", "BOGUS_TYPE")
        assertEquals("FAILED", fakeApi.lastUpdateCommandRequest?.state)
        assertTrue(fakeApi.lastUpdateCommandRequest?.failureReason?.contains("unknown command type", ignoreCase = true) == true)
    }

    @Test
    fun `executor acknowledges then reports EXECUTED on a successful start`() = runTest {
        val fakeApi = FakeApiService()
        val recordedStates = mutableListOf<String>()
        val trackingApi = object : ApiService by fakeApi {
            override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto {
                recordedStates.add(body.state)
                return fakeApi.updateCommand(id, body)
            }
        }
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val executor = CommandExecutor(trackingApi, manager, FakeUploader(), outputFileFactory = { File.createTempFile("cmd_exec_test_", ".m4a").apply { deleteOnExit() } }, isRemoteControlArmed = { true })
        executor.execute("cmd-4", "START_RECORDING")
        assertEquals(listOf("ACKNOWLEDGED", "EXECUTED"), recordedStates)
    }

    @Test
    fun `executor hands the stop result to the uploader and reports EXECUTED`() = runTest {
        val fakeApi = FakeApiService()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploader = FakeUploader()
        val executor = CommandExecutor(fakeApi, manager, uploader, outputFileFactory = { File.createTempFile("cmd_exec_test_", ".m4a").apply { deleteOnExit() } }, isRemoteControlArmed = { true })
        executor.execute("cmd-start", "START_RECORDING")
        executor.execute("cmd-stop", "STOP_RECORDING")

        assertEquals(1, uploader.uploadCallCount)
        assertEquals("command", uploader.lastResult?.stopReason)
        assertEquals("EXECUTED", fakeApi.lastUpdateCommandRequest?.state)
    }

    @Test
    fun `handleAutoStop uploads the result and reports EXECUTED on the start command`() = runTest {
        val fakeApi = FakeApiService()
        val manager = RecordingManager({ MediaRecorder() }, { 0L }) {}
        val uploader = FakeUploader()
        val executor = CommandExecutor(fakeApi, manager, uploader, outputFileFactory = { File.createTempFile("cmd_exec_test_", ".m4a").apply { deleteOnExit() } }, isRemoteControlArmed = { true })
        executor.execute("cmd-start", "START_RECORDING")

        val autoStopResult = RecordingResult(File.createTempFile("auto_stop_test_", ".m4a").apply { deleteOnExit() }, MAX_RECORDING_DURATION_MS, "duration limit reached")
        executor.handleAutoStop(autoStopResult)

        assertEquals(1, uploader.uploadCallCount)
        assertEquals("duration limit reached", uploader.lastResult?.stopReason)
        assertEquals("EXECUTED", fakeApi.lastUpdateCommandRequest?.state)
    }

    @Test
    fun `handleAutoStop is a no-op when no recording is tracked`() = runTest {
        val fakeApi = FakeApiService()
        val uploader = FakeUploader()
        val executor = CommandExecutor(fakeApi, fakeRecordingManager(), uploader, isRemoteControlArmed = { true })

        executor.handleAutoStop(RecordingResult(File.createTempFile("auto_stop_test_", ".m4a").apply { deleteOnExit() }, 0L, "duration limit reached"))

        assertEquals(0, uploader.uploadCallCount)
        assertEquals(null, fakeApi.lastUpdateCommandRequest)
    }
}
