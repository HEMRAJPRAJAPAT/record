package tech.tequity.record.controller.history

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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

/**
 * Fake [ApiService] test double for [RecordingHistoryViewModel] tests. Every other endpoint is
 * unused by these tests and throws if accidentally invoked. When [listRecordingsShouldFail] is
 * set, [listRecordings] throws instead of returning [listRecordingsResult].
 */
private class FakeApiService(
    private val listRecordingsResult: List<RecordingDto> = emptyList()
) : ApiService {

    var listRecordingsShouldFail = false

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
    ): RecordingCreatedDto = throw NotImplementedError("uploadRecording not used in these tests")

    override suspend fun listRecordings(): List<RecordingDto> {
        if (listRecordingsShouldFail) throw RuntimeException("Failed to list recordings")
        return listRecordingsResult
    }

    override suspend fun downloadRecording(id: String): Response<ResponseBody> =
        throw NotImplementedError("downloadRecording not used in these tests")
}

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingHistoryViewModelTest {

    @Test
    fun `refresh populates items from the API result`() = runTest {
        val fakeApi = FakeApiService(listRecordingsResult = listOf(RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z")))
        val vm = RecordingHistoryViewModel(fakeApi)
        vm.refresh()
        assertEquals(1, vm.uiState.value.items.size)
    }

    @Test
    fun `a failed refresh keeps the previous list and sets an error`() = runTest {
        val fakeApi = FakeApiService(listRecordingsResult = listOf(RecordingDto("r-1", "completed", 12, "command", "2026-12-11T00:00:00Z")))
        val vm = RecordingHistoryViewModel(fakeApi)
        vm.refresh()
        fakeApi.listRecordingsShouldFail = true
        vm.refresh()
        assertEquals(1, vm.uiState.value.items.size)
        assertNotNull(vm.uiState.value.error)
    }
}
