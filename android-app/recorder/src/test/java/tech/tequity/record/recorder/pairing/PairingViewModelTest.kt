package tech.tequity.record.recorder.pairing

import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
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
 * Fake [ApiService] test double with controllable return values for the endpoints
 * exercised by [PairingViewModel]. Every other endpoint is unused by these tests and
 * throws if accidentally invoked.
 */
private class FakeApiService(
    private val registerResult: DeviceRegistration = DeviceRegistration("device-default", "token-default"),
    private val registerError: Throwable? = null,
    private val startPairingResult: PairingCodeResponse = PairingCodeResponse("000000", "2026-01-01T00:00:00Z"),
    private val startPairingError: Throwable? = null,
    private val myPairingResult: PairingInfo = PairingInfo("pairing-default", "pending", null),
    private val myPairingError: Throwable? = null
) : ApiService {

    override suspend fun registerDevice(body: RegisterRequest): DeviceRegistration {
        registerError?.let { throw it }
        return registerResult
    }

    override suspend fun heartbeat(body: HeartbeatRequest): Response<Unit> =
        throw NotImplementedError("heartbeat not used in these tests")

    override suspend fun updateFcmToken(body: FcmTokenRequest): Response<Unit> =
        throw NotImplementedError("updateFcmToken not used in these tests")

    override suspend fun startPairing(): PairingCodeResponse {
        startPairingError?.let { throw it }
        return startPairingResult
    }

    override suspend fun claimPairing(body: ClaimPairingRequest): PairingInfo =
        throw NotImplementedError("claimPairing not used in these tests")

    override suspend fun getMyPairing(): PairingInfo {
        myPairingError?.let { throw it }
        return myPairingResult
    }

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

    override suspend fun listRecordings(): List<RecordingDto> =
        throw NotImplementedError("listRecordings not used in these tests")

    override suspend fun downloadRecording(id: String): Response<ResponseBody> =
        throw NotImplementedError("downloadRecording not used in these tests")
}

/** In-memory [TokenStoreApi] test double. */
private class FakeTokenStore : TokenStoreApi {
    private var token: String? = null
    override fun save(token: String) {
        this.token = token
    }
    override fun get(): String? = token
    override fun clear() {
        token = null
    }
}

class PairingViewModelTest {

    private val fakeTokenStore = FakeTokenStore()

    @Test
    fun `register success transitions Unregistered to Registered and stores token`() = runTest {
        val fakeApi = FakeApiService(registerResult = DeviceRegistration("dev-1", "tok-1"))
        val vm = PairingViewModel(fakeApi, fakeTokenStore)

        assertEquals(PairingUiState.Unregistered, vm.state.value)

        vm.register()

        assertEquals(PairingUiState.Registered, vm.state.value)
        assertEquals("tok-1", fakeTokenStore.get())
    }

    @Test
    fun `register failure transitions to Error`() = runTest {
        val fakeApi = FakeApiService(registerError = RuntimeException("boom"))
        val vm = PairingViewModel(fakeApi, fakeTokenStore)

        vm.register()

        assertEquals(PairingUiState.Error("boom"), vm.state.value)
    }

    @Test
    fun `startPairing success transitions Registered to AwaitingClaim with the returned code`() = runTest {
        val fakeApi = FakeApiService(startPairingResult = PairingCodeResponse("123456", "2026-12-11T00:10:00Z"))
        val vm = PairingViewModel(fakeApi, fakeTokenStore).apply { register(); startPairing() }

        assertEquals(PairingUiState.AwaitingClaim("123456"), vm.state.value)
    }

    @Test
    fun `refreshPairingStatus transitions AwaitingClaim to Paired once backend reports active`() = runTest {
        val fakeApi = FakeApiService(myPairingResult = PairingInfo("p-1", "active", "controller-1"))
        val vm = PairingViewModel(fakeApi, fakeTokenStore)

        vm.refreshPairingStatus()

        assertEquals(PairingUiState.Paired("controller-1"), vm.state.value)
    }

    @Test
    fun `refreshPairingStatus leaves state unchanged when pairing is not yet active`() = runTest {
        val fakeApi = FakeApiService(myPairingResult = PairingInfo("p-1", "pending", null))
        val vm = PairingViewModel(fakeApi, fakeTokenStore)

        vm.refreshPairingStatus()

        assertEquals(PairingUiState.Unregistered, vm.state.value)
    }
}
