package tech.tequity.record.recorder.upload

import java.io.File
import java.io.IOException
import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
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
import tech.tequity.record.recorder.recording.RecordingResult

/**
 * Fake [ApiService] test double whose only interesting behavior is `uploadRecording`: it fails
 * the first [failFirstNCalls] calls with an [IOException], then returns [uploadResult]. Every
 * other endpoint is unused by these tests and throws if accidentally invoked.
 */
private class FakeApiService(
    private val failFirstNCalls: Int = 0,
    private val uploadResult: RecordingCreatedDto = RecordingCreatedDto("r-1", "completed")
) : ApiService {
    var uploadCallCount = 0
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

    override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto =
        throw NotImplementedError("updateCommand not used in these tests")

    override suspend fun getCommand(id: String): CommandDto =
        throw NotImplementedError("getCommand not used in these tests")

    override suspend fun uploadRecording(
        file: MultipartBody.Part,
        startCommandId: RequestBody,
        stopCommandId: RequestBody?,
        durationSeconds: RequestBody,
        stopReason: RequestBody
    ): RecordingCreatedDto {
        uploadCallCount++
        if (uploadCallCount <= failFirstNCalls) {
            throw IOException("simulated network failure")
        }
        return uploadResult
    }

    override suspend fun listRecordings(): List<RecordingDto> =
        throw NotImplementedError("listRecordings not used in these tests")

    override suspend fun downloadRecording(id: String): Response<ResponseBody> =
        throw NotImplementedError("downloadRecording not used in these tests")
}

private fun fakeRecordingResult(): RecordingResult =
    RecordingResult(
        File.createTempFile("retrying_uploader_test_", ".m4a").apply { deleteOnExit() },
        12_000L,
        "command"
    )

class RetryingRecordingUploaderTest {

    @Test
    fun `upload succeeds on the first try`() = runTest {
        val fakeApi = FakeApiService(uploadResult = RecordingCreatedDto("r-1", "completed"))
        val uploader = RetryingRecordingUploader(fakeApi)
        val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
        assertTrue(success)
        assertEquals(1, fakeApi.uploadCallCount)
    }

    @Test
    fun `upload retries once after a network failure then succeeds`() = runTest {
        val fakeApi = FakeApiService(failFirstNCalls = 1, uploadResult = RecordingCreatedDto("r-1", "completed"))
        val uploader = RetryingRecordingUploader(fakeApi, BackoffPolicy(maxRetries = 5, initialDelayMs = 1))
        val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
        assertTrue(success)
        assertEquals(2, fakeApi.uploadCallCount)
    }

    @Test
    fun `upload gives up after maxRetries exhausted`() = runTest {
        val fakeApi = FakeApiService(failFirstNCalls = 10)
        val uploader = RetryingRecordingUploader(fakeApi, BackoffPolicy(maxRetries = 3, initialDelayMs = 1))
        val success = uploader.upload(fakeRecordingResult(), "cmd-1", "cmd-2")
        assertFalse(success)
        assertEquals(3, fakeApi.uploadCallCount)
    }
}
