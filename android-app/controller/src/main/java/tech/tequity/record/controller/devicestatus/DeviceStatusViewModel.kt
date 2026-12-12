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
    /** Id of the most recently sent command, which [lastCommandState] describes. */
    val lastCommandId: String? = null,
    val lastCommandState: String? = null,
    val lastError: String? = null,
    /**
     * Set when live status can't be obtained at all and won't recover on its own - currently only
     * when the backend rejects this device's credentials (socket close code 4401).
     */
    val connectionError: String? = null
)

/**
 * Drives the controller's device-status screen: sends START/STOP commands via [CommandSender]
 * and keeps [uiState] current from live [StatusSocketClient] events.
 *
 * Command state shown in [uiState] only ever describes the *most recently sent* command
 * (`lastCommandId`): socket events and fetch results for any other command are ignored, and for
 * that command a state is never replaced by an earlier lifecycle state (states only move
 * forward), so a stale update can never be displayed as the current outcome.
 *
 * Connection lifecycle:
 * - **Opened** (`onConnected`): the backend authenticates *after* the upgrade, so an open socket is
 *   not yet trusted. A one-shot catch-up [ApiService.getCommand] runs immediately (the backend
 *   never replays `command.updated` events missed while disconnected), but polling and the
 *   reconnect backoff are left alone.
 * - **Confirmed**: on the first [StatusEvent], or after the socket has stayed open for
 *   [stableConnectionMs]. Only now does polling stop and the backoff reset - plus another
 *   catch-up fetch, closing any gap between the first fetch and the socket going live.
 * - **Dropped** (`onDisconnected`): [DeviceStatusUiState.recorderOnline] becomes unknown, polling
 *   of the *current* `lastCommandId` every [pollIntervalMs] starts (if not already running - a
 *   socket flapping open/closed doesn't keep resetting its cadence), and a reconnect is scheduled
 *   with exponential backoff ([initialReconnectDelayMs] doubling up to [maxReconnectDelayMs]).
 *   Close code [StatusSocketClient.CLOSE_CODE_UNAUTHORIZED] is terminal instead: no reconnect, no
 *   polling (the same credential would be rejected), and [DeviceStatusUiState.connectionError].
 *
 * [initialLastCommandId] lets the screen restore the command it was showing (e.g. after rotation,
 * returning from history, or process death); it is fetched immediately on creation.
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
    private val maxReconnectDelayMs: Long = 30_000,
    private val stableConnectionMs: Long = 5_000,
    initialLastCommandId: String? = null
) {
    private val _uiState = MutableStateFlow(DeviceStatusUiState(lastCommandId = initialLastCommandId))
    val uiState: StateFlow<DeviceStatusUiState> = _uiState.asStateFlow()

    // Socket callbacks arrive on OkHttp threads while sends/polls resume on others, so the shared
    // bookkeeping below is @Volatile.
    @Volatile private var lastCommandId: String? = initialLastCommandId
    @Volatile private var connected = false
    @Volatile private var confirmed = false
    @Volatile private var closed = false
    @Volatile private var authRejected = false
    @Volatile private var pollJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile private var stableJob: Job? = null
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
     * event, fetch result), so a check against [lastCommandId] and the write it permits can't be
     * interleaved with another thread switching [lastCommandId]. Also guards [unmatchedUpdates].
     */
    private val commandStateLock = Any()

    init {
        connectSocket()
        refreshCommandState()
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
        stableJob?.cancel()
        stableJob = null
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
                        _uiState.value = _uiState.value.copy(
                            lastCommandId = command.id,
                            lastCommandState = command.state,
                            lastError = null
                        )
                        unmatchedUpdates.remove(command.id)?.let { early ->
                            applyCommandStateLocked(early.commandId, early.state, early.failureReason)
                        }
                    }
                    // Nothing trustworthy will push updates for this command until the socket is
                    // confirmed live, so (re)start polling now - for this command, on a fresh
                    // interval - rather than relying on a poll loop that may not exist.
                    if (!confirmed && !authRejected) restartPolling()
                },
                onFailure = { error ->
                    _uiState.value = _uiState.value.copy(lastError = error.message ?: "Failed to send command")
                }
            )
        }
    }

    private fun handleConnected() {
        if (closed) return
        connected = true
        stableJob?.cancel()
        stableJob = scope.launch {
            delay(stableConnectionMs)
            confirmConnection()
        }
        // Catch up on transitions broadcast while we were disconnected; the backend won't resend.
        refreshCommandState()
    }

    private fun handleEvent(event: StatusEvent) {
        if (closed) return
        // A real event proves the socket is authenticated and live.
        confirmConnection()
        when (event) {
            is StatusEvent.CommandUpdated -> synchronized(commandStateLock) {
                if (event.commandId == lastCommandId) {
                    applyCommandStateLocked(event.commandId, event.state, event.failureReason)
                } else {
                    // Not (yet) the current command: never let it overwrite current state.
                    rememberUnmatchedUpdateLocked(event)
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

    private fun handleDisconnected(closeCode: Int?) {
        if (closed) return
        connected = false
        confirmed = false
        stableJob?.cancel()
        stableJob = null
        _uiState.value = _uiState.value.copy(recorderOnline = null)

        if (closeCode == StatusSocketClient.CLOSE_CODE_UNAUTHORIZED) {
            // The backend rejected this device's token; retrying with it can never succeed.
            authRejected = true
            reconnectJob?.cancel()
            reconnectJob = null
            stopPolling()
            _uiState.value = _uiState.value.copy(
                connectionError = "This device's credentials were rejected by the server, so live " +
                    "status is unavailable. Re-register and pair this device again."
            )
            return
        }

        startPolling()
        scheduleReconnect()
    }

    private fun confirmConnection() {
        if (confirmed) return
        confirmed = true
        connected = true
        stableJob?.cancel()
        stableJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        nextReconnectDelayMs = initialReconnectDelayMs
        stopPolling()
        refreshCommandState()
    }

    private fun scheduleReconnect() {
        if (closed || authRejected || reconnectJob?.isActive == true) return
        val delayMs = nextReconnectDelayMs
        nextReconnectDelayMs = (delayMs * 2).coerceAtMost(maxReconnectDelayMs)
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!closed && !authRejected && !connected) connectSocket()
        }
    }

    /** One-shot fetch of the current command's state (no-op if no command is known yet). */
    private fun refreshCommandState() {
        if (closed || lastCommandId == null) return
        scope.launch { fetchCurrentCommand() }
    }

    private suspend fun fetchCurrentCommand() {
        val commandId = lastCommandId ?: return
        try {
            val command = api.getCommand(commandId)
            synchronized(commandStateLock) {
                applyCommandStateLocked(command.id, command.state, command.failureReason)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Transient failure; polling (if active) or the next catch-up will retry.
        }
    }

    /**
     * Writes [state] for [commandId] only if it's still the current command and [state] isn't an
     * earlier lifecycle state than what's already shown (a late/out-of-order result is stale).
     * Caller must hold [commandStateLock].
     */
    private fun applyCommandStateLocked(commandId: String, state: String, failureReason: String?) {
        if (commandId != lastCommandId) return
        val current = _uiState.value.lastCommandState
        if (current != null && stateRank(state) < stateRank(current)) return
        _uiState.value = _uiState.value.copy(lastCommandState = state, lastError = failureReason)
    }

    /** Caller must hold [commandStateLock]. */
    private fun rememberUnmatchedUpdateLocked(event: StatusEvent.CommandUpdated) {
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
        if (closed || authRejected || pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (true) {
                delay(pollIntervalMs)
                // Reads lastCommandId fresh each tick: a newer command may have been sent since.
                fetchCurrentCommand()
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
