package tech.tequity.record.recorder.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.DeviceRegistration
import tech.tequity.record.common.network.PairingCodeResponse
import tech.tequity.record.common.network.PairingInfo
import tech.tequity.record.common.network.RegisterRequest
import tech.tequity.record.recorder.testutil.RecordingFakeApi

private class InMemoryTokenStore(private var token: String? = null) : TokenStoreApi {
    override fun save(token: String) {
        this.token = token
    }
    override fun get(): String? = token
    override fun clear() {
        token = null
    }
}

private fun notFound(): HttpException =
    HttpException(Response.error<Any>(404, "{\"error\":\"no active pairing\"}".toResponseBody(null)))

/**
 * Pairing API fake built on [RecordingFakeApi] (which records FCM token uploads):
 * `getMyPairing` returns the queued [pairingResponses] in order (a null entry = 404 "no active
 * pairing"), repeating the last one.
 */
private class PairingApi(
    private val pairingResponses: List<PairingInfo?> = listOf(null),
    private val delegate: RecordingFakeApi = RecordingFakeApi()
) : ApiService by delegate {
    val fcmTokens get() = delegate.fcmTokens
    var registerCalls = 0
    private var pairingCalls = 0

    override suspend fun registerDevice(body: RegisterRequest): DeviceRegistration {
        registerCalls++
        return DeviceRegistration("dev-1", "tok-1")
    }

    override suspend fun startPairing(): PairingCodeResponse =
        PairingCodeResponse("123456", "2026-12-11T00:10:00Z")

    override suspend fun getMyPairing(): PairingInfo {
        val response = pairingResponses[minOf(pairingCalls, pairingResponses.size - 1)]
        pairingCalls++
        return response ?: throw notFound()
    }
}

/** Covers the I4 pairing-UI fixes and the registration side of C1 (FCM token upload). */
@OptIn(ExperimentalCoroutinesApi::class)
class PairingViewModelLifecycleTest {

    @Test
    fun `starts Registered, not Unregistered, when a device token is already stored`() {
        val vm = PairingViewModel(PairingApi(), InMemoryTokenStore("existing-token"))
        assertEquals(PairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `refreshOnLaunch resolves an existing pairing and re-sends the FCM token`() {
        val api = PairingApi(listOf(PairingInfo("p-1", "active", "controller-1")))
        val vm = PairingViewModel(api, InMemoryTokenStore("existing-token"), fcmTokenProvider = { "fcm-1" })

        vm.refreshOnLaunch()

        assertEquals(PairingUiState.Paired("controller-1"), vm.state.value)
        assertEquals(listOf("fcm-1"), api.fcmTokens.toList())
        assertEquals(0, api.registerCalls)
    }

    @Test
    fun `refreshOnLaunch does nothing for an unregistered device`() {
        val api = PairingApi()
        val vm = PairingViewModel(api, InMemoryTokenStore(), fcmTokenProvider = { "fcm-1" })
        vm.refreshOnLaunch()
        assertEquals(PairingUiState.Unregistered, vm.state.value)
        assertEquals(emptyList<String>(), api.fcmTokens.toList())
    }

    @Test
    fun `a 404 no-active-pairing leaves the state unchanged instead of showing an error`() {
        val vm = PairingViewModel(PairingApi(listOf(null)), InMemoryTokenStore("existing-token"))
        vm.refreshPairingStatus()
        assertEquals(PairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `register uploads the FCM token after storing the device token`() {
        val api = PairingApi()
        val store = InMemoryTokenStore()
        val vm = PairingViewModel(api, store, fcmTokenProvider = { "fcm-token-abc" })

        vm.register()

        assertEquals(PairingUiState.Registered, vm.state.value)
        assertEquals("tok-1", store.get())
        assertEquals(listOf("fcm-token-abc"), api.fcmTokens.toList())
    }

    @Test
    fun `register still succeeds if fetching the FCM token fails`() {
        val api = PairingApi()
        val vm = PairingViewModel(api, InMemoryTokenStore(), fcmTokenProvider = { throw IllegalStateException("no play services") })
        vm.register()
        assertEquals(PairingUiState.Registered, vm.state.value)
    }

    @Test
    fun `while awaiting a claim, polls until the controller claims the code`() = runTest {
        val api = PairingApi(listOf(null, null, PairingInfo("p-1", "active", "controller-9")))
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler))
        val vm = PairingViewModel(api, InMemoryTokenStore("tok"), scope = scope, pairingPollIntervalMs = 1_000)

        vm.startPairing()
        assertEquals(PairingUiState.AwaitingClaim("123456"), vm.state.value)

        advanceTimeBy(2_500) // two polls: both 404 (still waiting)
        assertEquals(PairingUiState.AwaitingClaim("123456"), vm.state.value)

        advanceTimeBy(1_000) // third poll: claimed
        assertEquals(PairingUiState.Paired("controller-9"), vm.state.value)
        // The poll loop exits on its own once no longer AwaitingClaim.
    }
}
