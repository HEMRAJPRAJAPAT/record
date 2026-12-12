package tech.tequity.record.recorder.pairing

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import retrofit2.HttpException
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.FcmTokenRequest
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
private const val HTTP_NOT_FOUND = 404

/** How often to poll for the controller claiming the pairing code while [PairingUiState.AwaitingClaim]. */
const val DEFAULT_PAIRING_POLL_INTERVAL_MS = 3_000L

/**
 * Drives the recorder device through registration and pairing with a controller device.
 *
 * An [androidx.lifecycle.ViewModel] so the activity can retain it across configuration changes
 * (rotation no longer resets the flow). It keeps its own [scope] rather than `viewModelScope`
 * (cancelled in [onCleared]): by default [Dispatchers.Unconfined], so state transitions are
 * observable synchronously in tests once the fake [ApiService] call returns; tests that need
 * virtual time (pairing-claim polling) inject a test-dispatcher scope.
 *
 * The initial state is [PairingUiState.Registered] when a device token is already stored, so a
 * relaunch never invites re-registering (which would mint a new device identity and orphan the
 * existing pairing); call [refreshOnLaunch] to then resolve whether it is already paired.
 *
 * [fcmTokenProvider] supplies this app's FCM push token; after registration (and on launch when
 * already registered) it is sent to the backend via [ApiService.updateFcmToken] — without it, the
 * backend has no way to deliver commands to this device. Null (the default, for tests that don't
 * care) skips the FCM sync.
 */
class PairingViewModel(
    private val api: ApiService,
    private val tokenStore: TokenStoreApi,
    private val fcmTokenProvider: (suspend () -> String)? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    private val pairingPollIntervalMs: Long = DEFAULT_PAIRING_POLL_INTERVAL_MS
) : ViewModel() {

    private val _state = MutableStateFlow<PairingUiState>(
        if (tokenStore.get() != null) PairingUiState.Registered else PairingUiState.Unregistered
    )
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    /** Whether a device token is stored (the device has a backend identity). */
    val isRegistered: Boolean
        get() = tokenStore.get() != null

    private var launchRefreshDone = false
    private var claimPollJob: Job? = null

    /** Registers this device with the backend, persists the device token, and sends the FCM token. */
    fun register() {
        scope.launch {
            try {
                val registration = api.registerDevice(RegisterRequest(role = ROLE_RECORDER))
                tokenStore.save(registration.deviceToken)
                _state.value = PairingUiState.Registered
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Registration failed")
                return@launch
            }
            syncFcmToken()
        }
    }

    /**
     * Once per ViewModel lifetime (i.e. per real app launch, not per rotation): if already
     * registered, re-sends the FCM token (covers a failed send at registration time) and
     * resolves the current pairing status.
     */
    fun refreshOnLaunch() {
        if (launchRefreshDone || tokenStore.get() == null) return
        launchRefreshDone = true
        scope.launch { syncFcmToken() }
        refreshPairingStatus()
    }

    /**
     * Requests a new pairing code from the backend, then polls until a controller claims it,
     * transitioning to [PairingUiState.Paired] without any user action.
     */
    fun startPairing() {
        scope.launch {
            try {
                val response = api.startPairing()
                _state.value = PairingUiState.AwaitingClaim(response.pairingCode)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Failed to start pairing")
                return@launch
            }
            startClaimPolling()
        }
    }

    /**
     * Polls the backend for this device's current pairing status, transitioning to [PairingUiState.Paired]
     * once a controller has claimed the pairing code. Leaves the current state unchanged if the
     * pairing is not yet active (including the backend's 404 "no active pairing").
     */
    fun refreshPairingStatus() {
        scope.launch {
            try {
                checkPairingStatus()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = PairingUiState.Error(e.message ?: "Failed to refresh pairing status")
            }
        }
    }

    private fun startClaimPolling() {
        claimPollJob?.cancel()
        claimPollJob = scope.launch {
            while (isActive && _state.value is PairingUiState.AwaitingClaim) {
                delay(pairingPollIntervalMs)
                if (_state.value !is PairingUiState.AwaitingClaim) break
                try {
                    checkPairingStatus()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Transient failure while waiting; keep showing the code and keep polling.
                }
            }
        }
    }

    private suspend fun checkPairingStatus() {
        val info = try {
            api.getMyPairing()
        } catch (e: HttpException) {
            if (e.code() == HTTP_NOT_FOUND) return // no active pairing yet
            throw e
        }
        val counterpartDeviceId = info.counterpartDeviceId
        if (info.status == PAIRING_STATUS_ACTIVE && counterpartDeviceId != null) {
            _state.value = PairingUiState.Paired(counterpartDeviceId)
        }
    }

    private suspend fun syncFcmToken() {
        val provider = fcmTokenProvider ?: return
        try {
            api.updateFcmToken(FcmTokenRequest(provider()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Non-fatal: retried on next launch (refreshOnLaunch) and whenever FCM rotates the
            // token (RecorderFcmService.onNewToken).
        }
    }

    override fun onCleared() {
        scope.cancel()
    }
}
