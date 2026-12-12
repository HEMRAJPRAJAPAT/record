package tech.tequity.record.recorder.fcm

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import tech.tequity.record.recorder.command.CommandDeduplicator
import tech.tequity.record.recorder.command.CommandExecutorHolder

/**
 * Receives remote commands (START_RECORDING / STOP_RECORDING) pushed from the
 * backend via FCM data messages, deduplicates redelivered pushes (FCM only
 * guarantees at-least-once delivery), and dispatches new ones to the real
 * `CommandExecutor` obtained from [CommandExecutorHolder] (this service is manifest-registered,
 * so it has no constructor injection available).
 */
class RecorderFcmService : FirebaseMessagingService() {

    private val deduplicator = CommandDeduplicator()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onMessageReceived(message: RemoteMessage) {
        val commandId = message.data["commandId"] ?: return
        val type = message.data["type"] ?: return

        if (deduplicator.isDuplicate(commandId)) {
            return
        }

        serviceScope.launch {
            CommandExecutorHolder.get(applicationContext).execute(commandId, type)
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
