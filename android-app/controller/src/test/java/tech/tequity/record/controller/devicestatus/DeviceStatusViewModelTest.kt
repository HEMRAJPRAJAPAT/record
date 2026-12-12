package tech.tequity.record.controller.devicestatus

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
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
import tech.tequity.record.controller.commands.CommandSender
import tech.tequity.record.controller.ws.StatusEvent
import tech.tequity.record.controller.ws.StatusSocketClient

/**
 * Fake [ApiService] test double for [CommandSender] and [DeviceStatusViewModel] tests. Every
 * other endpoint is unused by these tests and throws if accidentally invoked.
 * [createCommandHttpError], when set, synthesizes an [HttpException] with that status code from
 * [createCommand] instead of returning [createCommandResult].
 */
private class FakeApiService(
    private val createCommandResult: CommandDto = CommandDto("c-1", "START_RECORDING", "PENDING", "2026-12-11T00:00:00Z", null),
    private val createCommandHttpError: Int? = null,
    private val getCommandResult: CommandDto = CommandDto("c-1", "START_RECORDING", "EXECUTED", "2026-12-11T00:00:00Z", null)
) : ApiService {

    var getCommandCallCount = 0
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

    override suspend fun createCommand(body: CreateCommandRequest): CommandDto {
        createCommandHttpError?.let { code ->
            throw HttpException(Response.error<Any>(code, ResponseBody.create(null, "")))
        }
        return createCommandResult
    }

    override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto =
        throw NotImplementedError("updateCommand not used in these tests")

    override suspend fun getCommand(id: String): CommandDto {
        getCommandCallCount++
        return getCommandResult
    }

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

/**
 * Fake [StatusSocketClient] test double. [StatusSocketClient] is `open` specifically so this fake
 * can override [connect]/[disconnect] instead of touching any real network/WebSocket code; [emit]
 * and [triggerDisconnected] let tests drive the callbacks [DeviceStatusViewModel] registered.
 */
private class FakeStatusSocketClient : StatusSocketClient(baseWsUrl = "wss://example.test/status", tokenProvider = { null }) {
    private var onEvent: ((StatusEvent) -> Unit)? = null
    private var onDisconnected: (() -> Unit)? = null

    override fun connect(onEvent: (StatusEvent) -> Unit, onDisconnected: () -> Unit) {
        this.onEvent = onEvent
        this.onDisconnected = onDisconnected
    }

    override fun disconnect() {
        onEvent = null
        onDisconnected = null
    }

    fun emit(event: StatusEvent) {
        onEvent?.invoke(event)
    }

    fun triggerDisconnected() {
        onDisconnected?.invoke()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceStatusViewModelTest {

    private fun TestScope.testVmScope(): CoroutineScope = TestScope(StandardTestDispatcher(testScheduler))

    @Test
    fun `sendStart success returns a PENDING command`() = runTest {
        val fakeApi = FakeApiService(createCommandResult = CommandDto("c-1", "START_RECORDING", "PENDING", "2026-12-11T00:00:00Z", null))
        val sender = CommandSender(fakeApi)
        val result = sender.sendStart()
        assertTrue(result.isSuccess)
        assertEquals("PENDING", result.getOrNull()?.state)
    }

    @Test
    fun `sendStart failure (no active pairing) returns a descriptive error`() = runTest {
        val fakeApi = FakeApiService(createCommandHttpError = 403)
        val sender = CommandSender(fakeApi)
        val result = sender.sendStart()
        assertTrue(result.isFailure)
    }

    @Test
    fun `uiState lastCommandState updates when the socket delivers a CommandUpdated event`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService(), scope = testVmScope())
        vm.sendStart()
        advanceTimeBy(1)
        fakeSocket.emit(StatusEvent.CommandUpdated("c-1", "EXECUTED", null))
        assertEquals("EXECUTED", vm.uiState.value.lastCommandState)
    }

    @Test
    fun `uiState recorderOnline updates when the socket delivers a DeviceStatus event`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService(), scope = testVmScope())
        fakeSocket.emit(StatusEvent.DeviceStatus(recorderOnline = true))
        assertTrue(vm.uiState.value.recorderOnline)
    }

    @Test
    fun `a socket disconnect starts polling getCommand, which stops once the socket reconnects`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val fakeApi = FakeApiService(getCommandResult = CommandDto("c-1", "START_RECORDING", "EXECUTED", "2026-12-11T00:00:00Z", null))
        val vm = DeviceStatusViewModel(
            fakeSocket,
            CommandSender(fakeApi),
            fakeApi,
            pollIntervalMs = 1_000,
            scope = testVmScope()
        )
        vm.sendStart()
        advanceTimeBy(1)
        fakeSocket.triggerDisconnected()
        advanceTimeBy(2_500) // polling should have fired at least twice
        assertTrue(fakeApi.getCommandCallCount >= 2)

        fakeSocket.emit(StatusEvent.CommandUpdated("c-1", "EXECUTED", null)) // reconnect/event implies socket is back
        val countAfterReconnect = fakeApi.getCommandCallCount
        advanceTimeBy(5_000)
        assertEquals(countAfterReconnect, fakeApi.getCommandCallCount) // polling stopped
    }
}
