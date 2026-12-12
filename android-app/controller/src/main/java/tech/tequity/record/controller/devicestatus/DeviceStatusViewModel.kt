package tech.tequity.record.controller.devicestatus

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
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.CommandCreatedDto
import tech.tequity.record.controller.commands.CommandSender
import tech.tequity.record.controller.ws.StatusEvent
import tech.tequity.record.controller.ws.StatusSocketClient

/** UI state for the controller's live device-status and last-command screen. */
data class DeviceStatusUiState(
    /**
     * Whether the paired recorder is online, as last pushed by the backend over the live socket.
     * `null` means unknown: the socket has not delivered a status yet, or is currently
     * disconnected (a value from before the drop could be arbitrarily stale, so it's not shown).
     */
    val recorderOnline: Boolean? = null,
    val lastCommandState: String? = null,
    val lastError: String? = null
)

/**
 * Drives the controller's device-status screen: sends START/STOP commands via [CommandSender]
 * and keeps [uiState] current from live [StatusSocketClient] events.
 *
 * Command state shown in [uiState] only ever describes the *most recently sent* command
 * ([lastCommandId]): socket events and poll results for any other command are ignored, so a stale
 * update for an earlier command (e.g. START's EXECUTED) can never be displayed as the outcome of a
 * later one (e.g. STOP).
 *
 * While the socket is connected, [uiState] is updated purely from pushed [StatusEvent]s. While it
 * is disconnected:
 * - [DeviceStatusUiState.recorderOnline] is reported as unknown (`null`);
 * - the view model polls [ApiService.getCommand] every [pollIntervalMs] for whatever
 *   [lastCommandId] is *at that tick*, so the UI keeps advancing (e.g. PENDING -> EXECUTED);
 *   sending a new command while disconnected restarts that loop for the new command;
 * - it reconnects the socket with exponential backoff ([initialReconnectDelayMs] doubling up to
 *   [maxReconnectDelayMs]).
 * Polling stops, and the backoff resets, as soon as the socket reports it's open or any
 * [StatusEvent] arrives, so the socket and the poller are never both driving [uiState] at once.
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
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
    private val initialReconnectDelayMs: Long = 1_000,
    private val maxReconnectDelayMs: Long = 30_000
) {
    private val _uiState = MutableStateFlow(DeviceStatusUiState())
    val uiState: StateFlow<DeviceStatusUiState> = _uiState.asStateFlow()

    // Socket callbacks arrive on OkHttp threads while sends/polls resume on others, so the shared
    // bookkeeping below is @Volatile.
    @Volatile private var lastCommandId: String? = null
    @Volatile private var connected = false
    @Volatile private var closed = false
    @Volatile private var pollJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var nextReconnectDelayMs = initialReconnectDelayMs

    /**
     * Latest [StatusEvent.CommandUpdated] per command id that arrived before that command became
     * [lastCommandId]. The backend can push an update (e.g. an immediate delivery FAILED) before
     * the `POST /api/commands` response that tells us the new command's id is processed; without
     * this, such an update would be dropped as "stale" and the UI left at PENDING.
     */
    private val unmatchedUpdates = LinkedHashMap<String, StatusEvent.CommandUpdated>()

    /**
     * Guards every "is this the current command? then write its state" step (send result, socket
     * event, poll result), so a check against [lastCommandId] and the write it permits can't be
     * interleaved with another thread switching [lastCommandId]. Also guards [unmatchedUpdates].
     */
    private val commandStateLock = Any()

    init {
        connectSocket()
    }

    fun sendStart() = sendCommand(sender::sendStart)

    fun sendStop() = sendCommand(sender::sendStop)

    /**
     * Stops polling and reconnecting, disconnects the socket, and cancels [scope]. Call when the
     * screen goes away. Idempotent; once closed, nothing (including a late disconnect callback
     * from the socket) can restart polling or reconnection.
     */
    fun close() {
        closed = true
        stopPolling()
        reconnectJob?.cancel()
        reconnectJob = null
        socket.disconnect()
        scope.cancel()
    }

    private fun connectSocket() {
        socket.connect(onEvent = ::handleEvent, onDisconnected = ::handleDisconnected, onConnected = ::handleConnected)
    }

    private fun sendCommand(send: suspend () -> Result<CommandCreatedDto>) {
        scope.launch {
            send().fold(
                onSuccess = { command ->
                    synchronized(commandStateLock) {
                        lastCommandId = command.id
                        val earlyUpdate = unmatchedUpdates.remove(command.id)
                        _uiState.value = if (earlyUpdate != null && stateRank(earlyUpdate.state) > stateRank(command.state)) {
                            _uiState.value.copy(lastCommandState = earlyUpdate.state, lastError = earlyUpdate.failureReason)
                        } else {
                            _uiState.value.copy(lastCommandState = command.state, lastError = null)
                        }
                    }
                    // Nothing will push updates for this command while the socket is down, so
                    // (re)start polling now - for this command, on a fresh interval - rather than
                    // relying on a poll loop that may not exist (no command had been sent before
                    // the drop) or is mid-interval.
                    if (!connected) restartPolling()
                },
                onFailure = { error ->
                    _uiState.value = _uiState.value.copy(lastError = error.message ?: "Failed to send command")
                }
            )
        }
    }

    private fun handleConnected() {
        if (closed) return
        markConnected()
    }

    private fun handleEvent(event: StatusEvent) {
        if (closed) return
        // Any event arriving proves the socket is live, so the polling fallback is no longer needed.
        markConnected()
        when (event) {
            is StatusEvent.CommandUpdated -> synchronized(commandStateLock) {
                if (event.commandId == lastCommandId) {
                    _uiState.value = _uiState.value.copy(
                        lastCommandState = event.state,
                        lastError = event.failureReason
                    )
                } else {
                    // Not (yet) the current command: never let it overwrite current state.
                    rememberUnmatchedUpdate(event)
                }
            }
            is StatusEvent.DeviceStatus -> {
                _uiState.value = _uiState.value.copy(recorderOnline = event.recorderOnline)
            }
            is StatusEvent.RecordingCreated -> {
                // Not part of DeviceStatusUiState; nothing to update here.
            }
        }
    }

    private fun handleDisconnected() {
        if (closed) return
        connected = false
        _uiState.value = _uiState.value.copy(recorderOnline = null)
        startPolling()
        scheduleReconnect()
    }

    private fun markConnected() {
        connected = true
        nextReconnectDelayMs = initialReconnectDelayMs
        reconnectJob?.cancel()
        reconnectJob = null
        stopPolling()
    }

    private fun scheduleReconnect() {
        if (closed || reconnectJob?.isActive == true) return
        val delayMs = nextReconnectDelayMs
        nextReconnectDelayMs = (delayMs * 2).coerceAtMost(maxReconnectDelayMs)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!closed && !connected) connectSocket()
        }
    }

    /** Caller must hold [commandStateLock]. */
    private fun rememberUnmatchedUpdate(event: StatusEvent.CommandUpdated) {
        unmatchedUpdates.remove(event.commandId)
        unmatchedUpdates[event.commandId] = event
        while (unmatchedUpdates.size > MAX_UNMATCHED_UPDATES) {
            unmatchedUpdates.remove(unmatchedUpdates.keys.first())
        }
    }

    private fun restartPolling() {
        stopPolling()
        startPolling()
    }

    private fun startPolling() {
        if (closed || pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                delay(pollIntervalMs)
                // Read fresh each tick: the user may have sent a newer command since polling began.
                val commandId = lastCommandId ?: continue
                try {
                    val command = api.getCommand(commandId)
                    // Re-check after the request: a newer command may have been sent meanwhile,
                    // and this (older) result must not overwrite its state.
                    synchronized(commandStateLock) {
                        if (command.id == lastCommandId) {
                            _uiState.value = _uiState.value.copy(
                                lastCommandState = command.state,
                                lastError = command.failureReason
                            )
                        }
                    }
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

    private companion object {
        const val MAX_UNMATCHED_UPDATES = 8

        /** Lifecycle order of command states (backend/src/routes/commands.js VALID_STATES). */
        fun stateRank(state: String): Int = when (state) {
            "PENDING" -> 0
            "DELIVERED" -> 1
            "ACKNOWLEDGED" -> 2
            "EXECUTED", "FAILED", "EXPIRED" -> 3
            else -> -1
        }
    }
}
