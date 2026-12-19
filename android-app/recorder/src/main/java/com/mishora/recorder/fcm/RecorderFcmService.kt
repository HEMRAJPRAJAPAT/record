package com.mishora.recorder.fcm

import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import com.mishora.recorder.command.CommandExecutorHolder
import com.mishora.recorder.pairing.AndroidTokenStore

/**
 * Receives remote commands (START_RECORDING / STOP_RECORDING) pushed from the backend via FCM
 * data messages and hands them to the process-wide [com.mishora.recorder.command.CommandRuntime]
 * from [CommandExecutorHolder].
 *
 * This service deliberately owns no coroutine scope and no deduplication state: FCM destroys the
 * service shortly after [onMessageReceived] returns, which would cancel any per-instance scope
 * mid-command, and a redelivered push usually lands on a fresh instance, which would defeat any
 * per-instance dedup set. Both live in the runtime instead, for the life of the process.
 */
class RecorderFcmService : FirebaseMessagingService() {

    override fun onMessageReceived(message: RemoteMessage) {
        val commandId = message.data["commandId"] ?: return
        val type = message.data["type"] ?: return
        // Must run synchronously here, before any async dispatch, so the microphone foreground
        // service is started within the high-priority-push allowlist window (see its doc).
        CommandExecutorHolder.maybeBeginForegroundServiceForPush(applicationContext, commandId, type)
        CommandExecutorHolder.get(applicationContext).dispatch(commandId, type)
    }

    /**
     * FCM rotated this device's push token. Re-register it with the backend — but only once the
     * device itself is registered (has a device token to authenticate the call with); before
     * that, registration will send the current token itself (see `PairingViewModel.register`).
     */
    override fun onNewToken(token: String) {
        if (AndroidTokenStore(applicationContext).get() == null) return
        CommandExecutorHolder.get(applicationContext).syncFcmToken(token)
    }
}

/** Fetches this app instance's current FCM registration token. */
suspend fun currentFcmToken(): String = suspendCancellableCoroutine { continuation ->
    FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
        // Task.getResult() throws on a failed task, so only read it once success is known.
        val token = if (task.isSuccessful) task.result else null
        if (token != null) {
            continuation.resume(token)
        } else {
            continuation.resumeWithException(
                task.exception ?: IllegalStateException("FCM token unavailable")
            )
        }
    }
}
