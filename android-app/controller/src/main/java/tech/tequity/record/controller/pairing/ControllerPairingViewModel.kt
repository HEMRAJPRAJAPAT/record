package tech.tequity.record.controller.pairing

import androidx.lifecycle.ViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import retrofit2.HttpException
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.ClaimPairingRequest
import tech.tequity.record.common.network.PairingInfo
import tech.tequity.record.common.network.RegisterRequest

/**
 * UI state for the controller device's registration and pairing-code-entry flow.
 */
sealed class ControllerPairingUiState {
    object Unregistered : ControllerPairingUiState()
    object Registered : ControllerPairingUiState()

    /**
     * A device token is stored and the backend is being asked (`GET /api/pairings/me`) whether
     * this controller already has an active pairing - e.g. after process death, since pairing
     * state itself is not persisted locally.
     */
    object CheckingPairing : ControllerPairingUiState()
    object Claiming : ControllerPairingUiState()
    data class Paired(val recorderDeviceId: String) : ControllerPairingUiState()

    /**
     * [fromRegistration] distinguishes a [register] failure (the UI should offer a way back to
     * retry registration) from a [claim] failure (the UI should keep showing the pairing-code
     * entry so the user can retry or correct the code).
     */
    data class Error(val message: String, val fromRegistration: Boolean = false) : ControllerPairingUiState()
}

private const val ROLE_CONTROLLER = "controller"
private const val HTTP_NOT_FOUND = 404
private const val HTTP_GONE = 410
private const val HTTP_CONFLICT = 409
private const val CONFLICT_MESSAGE =
    "Already paired: either this controller or that recorder is already paired with another device"

/**
 * Drives the controller device through registration and pairing-code entry with a recorder
 * device.
 *
 * An [androidx.lifecycle.ViewModel] so the activity can retain it across configuration changes.
 * It keeps its own [scope] rather than `viewModelScope` (cancelled in [onCleared]): by default
 * [Dispatchers.Unconfined], so state transitions are observable synchronously in tests once the
 * fake [ApiService] call returns.
 *
 * When a device token is already stored, a relaunch never invites re-registering (which would
 * mint a new device identity). Instead the view model starts in
 * [ControllerPairingUiState.CheckingPairing] and asks the backend for this device's active
 * pairing: an active pairing restores [ControllerPairingUiState.Paired] without any user action
 * (the backend allows only one active pairing per controller, so re-claiming a code would be
 * impossible), and a 404 means there is none yet ([ControllerPairingUiState.Registered]).
 */
class ControllerPairingViewModel(
    private val api: ApiService,
    private val tokenStore: TokenStoreApi,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
) : ViewModel() {

    private val _state = MutableStateFlow<ControllerPairingUiState>(
        if (tokenStore.get() != null) ControllerPairingUiState.CheckingPairing else ControllerPairingUiState.Unregistered
    )
    val state: StateFlow<ControllerPairingUiState> = _state.asStateFlow()

    init {
        if (tokenStore.get() != null) {
            restorePairing()
        }
    }

    /**
     * Restores [ControllerPairingUiState.Paired] from the backend's record of this device's active
     * pairing. A 404 (no active pairing) leaves the device [ControllerPairingUiState.Registered]
     * so the user can enter a pairing code; any other failure (e.g. no network) also falls back to
     * code entry, but with an error explaining why - a later claim that hits 409 re-runs this
     * check (see [claim]), so a transient failure here can't strand an already-paired controller.
     */
    private fun restorePairing() {
        _state.value = ControllerPairingUiState.CheckingPairing
        scope.launch {
            _state.value = try {
                pairedStateOrNull(api.getMyPairing()) ?: ControllerPairingUiState.Registered
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                if (e.code() == HTTP_NOT_FOUND) {
                    ControllerPairingUiState.Registered
                } else {
                    ControllerPairingUiState.Error("Couldn't check pairing status (HTTP ${e.code()})")
                }
            } catch (e: Exception) {
                ControllerPairingUiState.Error("Couldn't check pairing status: ${e.message ?: "network error"}")
            }
        }
    }

    /** Registers this device with the backend and persists the device token. */
    fun register() {
        scope.launch {
            try {
                val registration = api.registerDevice(RegisterRequest(role = ROLE_CONTROLLER))
                tokenStore.save(registration.deviceToken)
                _state.value = ControllerPairingUiState.Registered
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = ControllerPairingUiState.Error(
                    message = e.message ?: "Registration failed",
                    fromRegistration = true
                )
            }
        }
    }

    /** Attempts to claim the given pairing code, pairing this device with its recorder. */
    fun claim(code: String) {
        _state.value = ControllerPairingUiState.Claiming
        scope.launch {
            try {
                val info = api.claimPairing(ClaimPairingRequest(pairingCode = code))
                val recorderDeviceId = info.counterpartDeviceId
                _state.value = if (recorderDeviceId != null) {
                    ControllerPairingUiState.Paired(recorderDeviceId)
                } else {
                    ControllerPairingUiState.Error("Pairing succeeded but no recorder device was returned")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: HttpException) {
                _state.value = if (e.code() == HTTP_CONFLICT) {
                    // 409 means *either* side already has an active pairing. If it's this
                    // controller (e.g. its Paired state was lost to process death and the launch-
                    // time check failed), recover that pairing rather than leaving the user stuck.
                    recoverPairingAfterConflict()
                } else {
                    ControllerPairingUiState.Error(messageForHttpError(e))
                }
            } catch (e: Exception) {
                _state.value = ControllerPairingUiState.Error(e.message ?: "Failed to claim pairing code")
            }
        }
    }

    private suspend fun recoverPairingAfterConflict(): ControllerPairingUiState = try {
        pairedStateOrNull(api.getMyPairing()) ?: ControllerPairingUiState.Error(CONFLICT_MESSAGE)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ControllerPairingUiState.Error(CONFLICT_MESSAGE)
    }

    private fun pairedStateOrNull(info: PairingInfo): ControllerPairingUiState.Paired? =
        info.counterpartDeviceId?.let { ControllerPairingUiState.Paired(it) }

    private fun messageForHttpError(e: HttpException): String = when (e.code()) {
        HTTP_NOT_FOUND -> "Invalid or expired pairing code"
        HTTP_GONE -> "Pairing code expired"
        HTTP_CONFLICT -> CONFLICT_MESSAGE
        else -> e.message() ?: "Failed to claim pairing code"
    }

    override fun onCleared() {
        scope.cancel()
    }
}
