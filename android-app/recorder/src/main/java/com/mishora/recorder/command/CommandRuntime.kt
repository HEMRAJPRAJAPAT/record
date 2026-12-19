package com.mishora.recorder.command

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.mishora.common.network.ApiService
import com.mishora.common.network.FcmTokenRequest
import com.mishora.recorder.recording.RecordingManager
import com.mishora.recorder.recording.RecordingResult

private const val TAG = "CommandRuntime"

/**
 * Process-lifetime command-execution state, owned by [CommandExecutorHolder]:
 * - [scope]: where commands run. It lives as long as the process, NOT as long as the
 *   short-lived `FirebaseMessagingService` instance that received the push, so a command keeps
 *   running after that service is destroyed. It carries a [CoroutineExceptionHandler] as a last
 *   resort so nothing that escapes [CommandExecutor]'s own exception boundary can crash the app.
 * - [deduplicator]: survives across FCM service instances, so a redelivered push that lands on a
 *   fresh service instance is still recognised as a duplicate (in-memory, for the process
 *   lifetime).
 * - a [Mutex] serializing every executor entry point (commands, auto-stop, disarm), so a STOP can
 *   never run concurrently with an in-flight START, and [CommandExecutor]'s mutable state is only
 *   ever touched by one coroutine at a time. The mutex is fair (FIFO), so commands run in arrival
 *   order.
 */
class CommandRuntime(
    private val executor: CommandExecutor,
    private val recordingManager: RecordingManager,
    private val api: ApiService,
    val scope: CoroutineScope = defaultScope(),
    private val deduplicator: CommandDeduplicator = CommandDeduplicator()
) {
    private val mutex = Mutex()

    /** Whether a recording is currently in progress. A best-effort read for the push handler. */
    val isRecording: Boolean get() = recordingManager.isRecording

    /**
     * Non-consuming peek at whether [commandId] has already been seen (e.g. a redelivered push).
     * Does not itself count as "seeing" the id — [dispatch] still does that bookkeeping.
     */
    fun isLikelyDuplicate(commandId: String): Boolean = deduplicator.alreadySeen(commandId)

    /**
     * Queues [commandId] for serialized execution, unless it is a duplicate of one already
     * seen. Returns the launched job, or null if the command was dropped as a duplicate.
     */
    fun dispatch(commandId: String, type: String): Job? {
        if (deduplicator.isDuplicate(commandId)) return null
        return scope.launch { mutex.withLock { executor.execute(commandId, type) } }
    }

    /** Queues upload/reporting of a recording that [RecordingManager] auto-stopped. */
    fun dispatchAutoStop(result: RecordingResult): Job =
        scope.launch { mutex.withLock { executor.handleAutoStop(result) } }

    /**
     * Remote control was disarmed: cuts the microphone immediately (synchronously, without
     * waiting behind queued commands), then queues upload/reporting of the stopped recording.
     * The queued step also stops any recording that a START already in flight managed to begin.
     */
    fun disarm(reason: String): Job {
        val stopped = try {
            recordingManager.stop(reason)
        } catch (e: Exception) {
            Log.e(TAG, "Stopping recording on disarm failed", e)
            null
        }
        return scope.launch { mutex.withLock { executor.handleDisarm(stopped, reason) } }
    }

    /** Sends [fcmToken] to the backend so commands can be pushed to this device. */
    fun syncFcmToken(fcmToken: String): Job = scope.launch {
        try {
            val response = api.updateFcmToken(FcmTokenRequest(fcmToken))
            if (!response.isSuccessful) {
                Log.w(TAG, "FCM token update rejected: HTTP ${response.code()}")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "FCM token update failed", e)
        }
    }

    companion object {
        fun defaultScope(): CoroutineScope = CoroutineScope(
            SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e ->
                Log.e(TAG, "Uncaught exception in command runtime", e)
            }
        )
    }
}
