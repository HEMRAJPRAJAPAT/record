package tech.tequity.record.controller.pairing

import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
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
 * Fake [ApiService] test double with controllable return values for the endpoints exercised by
 * [ControllerPairingViewModel]. Every other endpoint is unused by these tests and throws if
 * accidentally invoked. [claimHttpError] synthesizes an [HttpException] with the given status
 * code, to exercise [ControllerPairingViewModel.claim]'s per-status error mapping.
 * [myPairingResult]/[myPairingHttpError] control `GET /api/pairings/me`; when neither is set it
 * answers 404 (no active pairing), like the real backend for an unpaired device.
 */
private class FakeApiService(
    private val registerResult: DeviceRegistration = DeviceRegistration("device-default", "token-default"),
    private var registerError: Throwable? = null,
    private val claimResult: PairingInfo = PairingInfo("pairing-default", "active", "recorder-default"),
    private val claimHttpError: Int? = null,
    private val myPairingResult: PairingInfo? = null,
    private val myPairingHttpError: Int? = null
) : ApiService {

    /** Clears a one-shot [registerError] so a subsequent [registerDevice] call can succeed. */
    fun clearRegisterError() {
        registerError = null
    }

    override suspend fun registerDevice(body: RegisterRequest): DeviceRegistration {
        registerError?.let { throw it }
        return registerResult
    }

    override suspend fun heartbeat(body: HeartbeatRequest): Response<Unit> =
        throw NotImplementedError("heartbeat not used in these tests")

    override suspend fun updateFcmToken(body: FcmTokenRequest): Response<Unit> =
        throw NotImplementedError("updateFcmToken not used in these tests")

    override suspend fun startPairing(): PairingCodeResponse =
        throw NotImplementedError("startPairing not used in these tests")

    override suspend fun claimPairing(body: ClaimPairingRequest): PairingInfo {
        claimHttpError?.let { code ->
            throw HttpException(
                Response.error<Any>(
                    code,
                    ResponseBody.create(null, "")
                )
            )
        }
        return claimResult
    }

    var getMyPairingCallCount = 0
        private set

    override suspend fun getMyPairing(): PairingInfo {
        getMyPairingCallCount++
        myPairingHttpError?.let { code ->
            throw HttpException(Response.error<Any>(code, ResponseBody.create(null, "")))
        }
        // Unconfigured: behave like the backend for a device with no active pairing.
        return myPairingResult ?: throw HttpException(Response.error<Any>(404, ResponseBody.create(null, "")))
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

class ControllerPairingViewModelTest {

    private val fakeTokenStore = FakeTokenStore()

    @Test
    fun `register stores token and transitions to Registered`() = runTest {
        val fakeApi = FakeApiService(registerResult = DeviceRegistration("dev-1", "tok-1"))
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
        vm.register()
        assertEquals(ControllerPairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `register failure transitions to a registration Error, and retrying register succeeds`() = runTest {
        val fakeApi = FakeApiService(
            registerResult = DeviceRegistration("dev-1", "tok-1"),
            registerError = RuntimeException("network down")
        )
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)

        vm.register()

        val errorState = vm.state.value
        assertTrue(errorState is ControllerPairingUiState.Error)
        assertTrue((errorState as ControllerPairingUiState.Error).fromRegistration)

        fakeApi.clearRegisterError()
        vm.register()

        assertEquals(ControllerPairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `claim success transitions Registered to Paired with the recorder device id`() = runTest {
        val fakeApi = FakeApiService(claimResult = PairingInfo("p-1", "active", "recorder-1"))
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
        vm.claim("123456")
        assertEquals(ControllerPairingUiState.Paired("recorder-1"), vm.state.value)
    }

    @Test
    fun `claim with a wrong or expired code shows a specific error`() = runTest {
        val fakeApi = FakeApiService(claimHttpError = 404)
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
        vm.claim("000000")
        val state = vm.state.value
        assertTrue(state is ControllerPairingUiState.Error)
        assertTrue((state as ControllerPairingUiState.Error).message.contains("invalid", ignoreCase = true))
    }

    @Test
    fun `claim against an already-paired recorder shows a conflict-specific error`() = runTest {
        val fakeApi = FakeApiService(claimHttpError = 409)
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
        vm.claim("123456")
        val state = vm.state.value
        assertTrue(state is ControllerPairingUiState.Error)
        assertTrue((state as ControllerPairingUiState.Error).message.contains("already paired", ignoreCase = true))
    }

    @Test
    fun `claim 409 when this controller is already paired recovers the existing pairing`() = runTest {
        val fakeApi = FakeApiService(
            claimHttpError = 409,
            myPairingResult = PairingInfo("p-1", "active", "recorder-1")
        )
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore).apply { register() }
        vm.claim("123456")
        assertEquals(ControllerPairingUiState.Paired("recorder-1"), vm.state.value)
    }

    @Test
    fun `starting with a stored token and an active backend pairing reaches Paired without user action`() = runTest {
        fakeTokenStore.save("tok-1")
        val fakeApi = FakeApiService(myPairingResult = PairingInfo("p-1", "active", "recorder-1"))
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
        assertEquals(ControllerPairingUiState.Paired("recorder-1"), vm.state.value)
        assertEquals(1, fakeApi.getMyPairingCallCount)
    }

    @Test
    fun `starting with a stored token and no active backend pairing (404) lands on Registered`() = runTest {
        fakeTokenStore.save("tok-1")
        val fakeApi = FakeApiService(myPairingHttpError = 404)
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
        assertEquals(ControllerPairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `starting with a stored token when the pairing check fails shows a non-registration error`() = runTest {
        fakeTokenStore.save("tok-1")
        val fakeApi = FakeApiService(myPairingHttpError = 500)
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
        val state = vm.state.value
        assertTrue(state is ControllerPairingUiState.Error)
        assertTrue(!(state as ControllerPairingUiState.Error).fromRegistration)
    }

    @Test
    fun `starting without a stored token does not query the backend pairing`() = runTest {
        val fakeApi = FakeApiService()
        val vm = ControllerPairingViewModel(fakeApi, fakeTokenStore)
        assertEquals(ControllerPairingUiState.Unregistered, vm.state.value)
        assertEquals(0, fakeApi.getMyPairingCallCount)
    }
}
