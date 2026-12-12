package tech.tequity.record.controller.devicestatus

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.controller.commands.CommandSender
import tech.tequity.record.controller.ws.StatusEvent
import tech.tequity.record.controller.ws.StatusSocketClient

/** UI state for the controller's live device-status and last-command screen. */
data class DeviceStatusUiState(
    val recorderOnline: Boolean = false,
    val lastCommandState: String? = null,
    val lastError: String? = null
)

/**
 * Drives the controller's device-status screen: sends START/STOP commands via [CommandSender]
 * and keeps [uiState] current from live [StatusSocketClient] events.
 *
 * While the socket is connected, [uiState] is updated purely from pushed [StatusEvent]s. If the
 * socket disconnects, this falls back to polling [ApiService.getCommand] for the most recently
 * sent command every [pollIntervalMs], so the UI keeps advancing (e.g. PENDING -> EXECUTED) even
 * without a live connection. Polling stops as soon as any [StatusEvent] arrives again - including
 * the event that proves the socket reconnected - so the socket and the poller are never both
 * driving [uiState] at once.
 *
 * Keeps its own [scope] (cancelled in [close]) rather than `viewModelScope`, matching
 * [tech.tequity.record.controller.pairing.ControllerPairingViewModel]'s pattern, so tests can
 * supply a `TestScope` backed by their `runTest` scheduler.
 */
class DeviceStatusViewModel(
    private val socket: StatusSocketClient,
    private val sender: CommandSender,
    private val api: ApiService,
    private val pollIntervalMs: Long = 10_000,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
) {
    private val _uiState = MutableStateFlow(DeviceStatusUiState())
    val uiState: StateFlow<DeviceStatusUiState> = _uiState.asStateFlow()

    private var lastCommandId: String? = null
    private var pollJob: Job? = null

    init {
        socket.connect(onEvent = ::handleEvent, onDisconnected = ::startPolling)
    }

    fun sendStart() = sendCommand(sender::sendStart)

    fun sendStop() = sendCommand(sender::sendStop)

    /** Stops polling (if active) and disconnects the socket. Call when the screen goes away. */
    fun close() {
        stopPolling()
        socket.disconnect()
    }

    private fun sendCommand(send: suspend () -> Result<tech.tequity.record.common.network.CommandDto>) {
        scope.launch {
            send().fold(
                onSuccess = { command ->
                    lastCommandId = command.id
                    _uiState.value = _uiState.value.copy(lastCommandState = command.state, lastError = null)
                },
                onFailure = { error ->
                    _uiState.value = _uiState.value.copy(lastError = error.message ?: "Failed to send command")
                }
            )
        }
    }

    private fun handleEvent(event: StatusEvent) {
        // Any event arriving proves the socket is live, so the polling fallback is no longer needed.
        stopPolling()
        when (event) {
            is StatusEvent.CommandUpdated -> {
                _uiState.value = _uiState.value.copy(
                    lastCommandState = event.state,
                    lastError = event.failureReason
                )
            }
            is StatusEvent.DeviceStatus -> {
                _uiState.value = _uiState.value.copy(recorderOnline = event.recorderOnline)
            }
            is StatusEvent.RecordingCreated -> {
                // Not part of DeviceStatusUiState; nothing to update here.
            }
        }
    }

    private fun startPolling() {
        if (pollJob?.isActive == true) return
        val commandId = lastCommandId ?: return
        pollJob = scope.launch {
            while (true) {
                delay(pollIntervalMs)
                try {
                    val command = api.getCommand(commandId)
                    _uiState.value = _uiState.value.copy(
                        lastCommandState = command.state,
                        lastError = command.failureReason
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Transient failure; keep polling rather than killing the fallback loop.
                }
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }
}
