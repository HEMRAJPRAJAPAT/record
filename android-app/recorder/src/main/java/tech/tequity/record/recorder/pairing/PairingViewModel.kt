package tech.tequity.record.recorder.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.RegisterRequest

/**
 * UI state for the recorder device's registration and pairing flow.
 */
sealed class PairingUiState {
    object Unregistered : PairingUiState()
    object Registered : PairingUiState()
    data class AwaitingClaim(val code: String) : PairingUiState()
    data class Paired(val controllerDeviceId: String) : PairingUiState()
    data class Error(val message: String) : PairingUiState()
}

private const val ROLE_RECORDER = "recorder"
private const val PAIRING_STATUS_ACTIVE = "active"

/**
 * Drives the recorder device through registration and pairing with a controller device.
 *
 * Network calls are launched on an internal [CoroutineScope] using [Dispatchers.Unconfined] so
 * that state transitions are observable synchronously once the (non-suspending, in tests)
 * [ApiService] fake call returns, without requiring callers to manage coroutine dispatchers.
 */
class PairingViewModel(
    private val api: ApiService,
    private val tokenStore: TokenStoreApi
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val _state = MutableStateFlow<PairingUiState>(PairingUiState.Unregistered)
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    /** Registers this device with the backend and persists the returned device token. */
    fun register() {
        scope.launch {
            try {
                val registration = api.registerDevice(RegisterRequest(role = ROLE_RECORDER))
                tokenStore.save(registration.deviceToken)
                _state.value = PairingUiState.Registered
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Registration failed")
            }
        }
    }

    /** Requests a new pairing code from the backend and awaits a controller to claim it. */
    fun startPairing() {
        scope.launch {
            try {
                val response = api.startPairing()
                _state.value = PairingUiState.AwaitingClaim(response.pairingCode)
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Failed to start pairing")
            }
        }
    }

    /**
     * Polls the backend for this device's current pairing status, transitioning to [PairingUiState.Paired]
     * once a controller has claimed the pairing code. Leaves the current state unchanged if the
     * pairing is not yet active.
     */
    fun refreshPairingStatus() {
        scope.launch {
            try {
                val info = api.getMyPairing()
                val counterpartDeviceId = info.counterpartDeviceId
                if (info.status == PAIRING_STATUS_ACTIVE && counterpartDeviceId != null) {
                    _state.value = PairingUiState.Paired(counterpartDeviceId)
                }
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Failed to refresh pairing status")
            }
        }
    }
}
