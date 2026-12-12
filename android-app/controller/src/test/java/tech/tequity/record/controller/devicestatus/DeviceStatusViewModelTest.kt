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
import org.junit.Assert.assertNull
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
    private val createCommandResult: CommandCreatedDto = CommandCreatedDto("c-1", "PENDING", "2026-12-11T00:00:00Z"),
    private val createCommandHttpError: Int? = null,
    private val getCommandResult: CommandDto = CommandDto("c-1", "START_RECORDING", "EXECUTED", "2026-12-11T00:00:00Z", null),
    /** If non-empty, successive [createCommand] calls return these in order (overriding [createCommandResult]). */
    createCommandResults: List<CommandCreatedDto> = emptyList(),
    /** Per-id [getCommand] results; ids not present fall back to [getCommandResult]. */
    private val getCommandResultsById: Map<String, CommandDto> = emptyMap()
) : ApiService {

    private val queuedCreateResults = ArrayDeque(createCommandResults)

    var getCommandCallCount = 0
        private set

    /** Every id [getCommand] was called with, in order. */
    val getCommandIds = mutableListOf<String>()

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

    override suspend fun createCommand(body: CreateCommandRequest): CommandCreatedDto {
        createCommandHttpError?.let { code ->
            throw HttpException(Response.error<Any>(code, ResponseBody.create(null, "")))
        }
        return queuedCreateResults.removeFirstOrNull() ?: createCommandResult
    }

    override suspend fun updateCommand(id: String, body: CommandUpdateRequest): CommandDto =
        throw NotImplementedError("updateCommand not used in these tests")

    override suspend fun getCommand(id: String): CommandDto {
        getCommandCallCount++
        getCommandIds.add(id)
        return getCommandResultsById[id] ?: getCommandResult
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
 * can override [connect]/[disconnect] instead of touching any real network/WebSocket code; [open],
 * [emit] and [triggerDisconnected] let tests drive the callbacks [DeviceStatusViewModel]
 * registered on its most recent [connect] (so a reconnect is observable via [connectCount]).
 *
 * [firesDisconnectedOnClientDisconnect] simulates the worst case behind the final review's I1
 * finding - a socket whose own client-initiated [disconnect] still reports a disconnect (as the
 * real client's OkHttp `onClosed` used to) - to prove the view model itself is leak-proof too.
 */
private class FakeStatusSocketClient(
    private val firesDisconnectedOnClientDisconnect: Boolean = false
) : StatusSocketClient(baseWsUrl = "wss://example.test/status", tokenProvider = { null }) {
    private var onEvent: ((StatusEvent) -> Unit)? = null
    private var onDisconnected: (() -> Unit)? = null
    private var onConnected: (() -> Unit)? = null

    var connectCount = 0
        private set

    override fun connect(onEvent: (StatusEvent) -> Unit, onDisconnected: () -> Unit, onConnected: () -> Unit) {
        connectCount++
        this.onEvent = onEvent
        this.onDisconnected = onDisconnected
        this.onConnected = onConnected
    }

    override fun disconnect() {
        val disconnected = onDisconnected
        onEvent = null
        onDisconnected = null
        onConnected = null
        if (firesDisconnectedOnClientDisconnect) disconnected?.invoke()
    }

    /** Simulates the socket's upgrade completing. */
    fun open() {
        onConnected?.invoke()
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
        val fakeApi = FakeApiService(createCommandResult = CommandCreatedDto("c-1", "PENDING", "2026-12-11T00:00:00Z"))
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
        assertEquals(true, vm.uiState.value.recorderOnline)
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

    private fun cmd(id: String, type: String, state: String) =
        CommandDto(id, type, state, "2026-12-11T00:00:00Z", null)

    @Test
    fun `sending a command while disconnected starts polling even with no command sent before the drop`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val fakeApi = FakeApiService()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(fakeApi), fakeApi, pollIntervalMs = 1_000, scope = testVmScope())
        fakeSocket.open()
        fakeSocket.triggerDisconnected() // no command sent yet
        advanceTimeBy(5_000)
        assertEquals(0, fakeApi.getCommandCallCount)

        vm.sendStart()
        advanceTimeBy(2_500)

        assertTrue(fakeApi.getCommandCallCount >= 2)
        assertEquals(listOf("c-1"), fakeApi.getCommandIds.distinct())
        assertEquals("EXECUTED", vm.uiState.value.lastCommandState)
        vm.close()
    }

    // Guards C2(c): the poller used to keep fetching the commandId captured when polling started,
    // so after START then STOP it overwrote the UI with START's EXECUTED - reporting a STOP that
    // never ran as EXECUTED.
    @Test
    fun `polling follows the newest command, never reporting an older command's state`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val fakeApi = FakeApiService(
            createCommandResults = listOf(
                CommandCreatedDto("start-1", "PENDING", "2026-12-11T00:00:00Z"),
                CommandCreatedDto("stop-1", "PENDING", "2026-12-11T00:00:00Z")
            ),
            getCommandResultsById = mapOf(
                "start-1" to cmd("start-1", "START_RECORDING", "EXECUTED"),
                "stop-1" to cmd("stop-1", "STOP_RECORDING", "DELIVERED")
            )
        )
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(fakeApi), fakeApi, pollIntervalMs = 1_000, scope = testVmScope())
        fakeSocket.open()
        vm.sendStart()
        advanceTimeBy(1)
        fakeSocket.triggerDisconnected()
        advanceTimeBy(1_500) // one poll of start-1
        assertEquals("EXECUTED", vm.uiState.value.lastCommandState)

        vm.sendStop()
        advanceTimeBy(1)
        assertEquals("PENDING", vm.uiState.value.lastCommandState)
        val callsBeforeStop = fakeApi.getCommandIds.size
        advanceTimeBy(3_500)

        assertTrue(fakeApi.getCommandIds.size > callsBeforeStop)
        assertEquals(listOf("stop-1"), fakeApi.getCommandIds.drop(callsBeforeStop).distinct())
        assertEquals("DELIVERED", vm.uiState.value.lastCommandState)
        vm.close()
    }

    @Test
    fun `a CommandUpdated event for a stale or mismatched commandId is ignored`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService(), scope = testVmScope())
        fakeSocket.open()
        vm.sendStart() // c-1, PENDING
        advanceTimeBy(1)

        fakeSocket.emit(StatusEvent.CommandUpdated("some-older-command", "EXECUTED", null))

        assertEquals("PENDING", vm.uiState.value.lastCommandState)
        vm.close()
    }

    @Test
    fun `a CommandUpdated event arriving before the create response is applied once the id is known`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService(), scope = testVmScope())
        fakeSocket.open()
        fakeSocket.emit(StatusEvent.CommandUpdated("c-1", "FAILED", "no fcm_token registered for recorder"))
        assertEquals(null, vm.uiState.value.lastCommandState)

        vm.sendStart() // response says c-1 PENDING, but the earlier push already moved it on
        advanceTimeBy(1)

        assertEquals("FAILED", vm.uiState.value.lastCommandState)
        assertEquals("no fcm_token registered for recorder", vm.uiState.value.lastError)
        vm.close()
    }

    @Test
    fun `recorderOnline becomes unknown while the socket is disconnected`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(FakeApiService()), FakeApiService(), scope = testVmScope())
        fakeSocket.emit(StatusEvent.DeviceStatus(recorderOnline = true))
        assertEquals(true, vm.uiState.value.recorderOnline)

        fakeSocket.triggerDisconnected()

        assertNull(vm.uiState.value.recorderOnline)
        vm.close()
    }

    @Test
    fun `the socket reconnects with backoff after a drop, and the backoff resets once connected`() = runTest {
        val fakeSocket = FakeStatusSocketClient()
        val vm = DeviceStatusViewModel(
            fakeSocket, CommandSender(FakeApiService()), FakeApiService(),
            scope = testVmScope(), initialReconnectDelayMs = 1_000, maxReconnectDelayMs = 4_000
        )
        assertEquals(1, fakeSocket.connectCount)
        fakeSocket.open()

        fakeSocket.triggerDisconnected()
        advanceTimeBy(999)
        assertEquals(1, fakeSocket.connectCount)
        advanceTimeBy(2)
        assertEquals(2, fakeSocket.connectCount) // first retry after 1s

        fakeSocket.triggerDisconnected() // retry failed
        advanceTimeBy(1_999)
        assertEquals(2, fakeSocket.connectCount)
        advanceTimeBy(2)
        assertEquals(3, fakeSocket.connectCount) // second retry after 2s

        fakeSocket.triggerDisconnected()
        advanceTimeBy(4_001)
        assertEquals(4, fakeSocket.connectCount) // third retry after 4s
        fakeSocket.triggerDisconnected()
        advanceTimeBy(4_001)
        assertEquals(5, fakeSocket.connectCount) // capped at 4s

        fakeSocket.open() // reconnected
        fakeSocket.emit(StatusEvent.DeviceStatus(recorderOnline = false))
        assertEquals(false, vm.uiState.value.recorderOnline)
        advanceTimeBy(60_000)
        assertEquals(5, fakeSocket.connectCount) // no retries while connected

        fakeSocket.triggerDisconnected()
        advanceTimeBy(1_001)
        assertEquals(6, fakeSocket.connectCount) // backoff reset to 1s
        vm.close()
    }

    // Guards I1: close() -> socket disconnect -> (OkHttp onClosed) -> onDisconnected used to
    // restart polling on a never-cancelled scope, leaking one infinite getCommand loop per visit.
    @Test
    fun `close leaves no poller or reconnect running, even if the socket reports the disconnect`() = runTest {
        val fakeSocket = FakeStatusSocketClient(firesDisconnectedOnClientDisconnect = true)
        val fakeApi = FakeApiService()
        val vm = DeviceStatusViewModel(fakeSocket, CommandSender(fakeApi), fakeApi, pollIntervalMs = 1_000, scope = testVmScope())
        fakeSocket.open()
        vm.sendStart()
        advanceTimeBy(1)
        fakeSocket.triggerDisconnected()
        advanceTimeBy(1_500)
        assertTrue(fakeApi.getCommandCallCount >= 1) // polling was active before close

        vm.close()
        val callsAtClose = fakeApi.getCommandCallCount
        val connectsAtClose = fakeSocket.connectCount
        advanceTimeBy(60_000) // many poll intervals and reconnect delays

        assertEquals(callsAtClose, fakeApi.getCommandCallCount)
        assertEquals(connectsAtClose, fakeSocket.connectCount)
    }
}
