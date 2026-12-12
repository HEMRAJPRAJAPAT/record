package tech.tequity.record.recorder.command

/**
 * Dispatches a decoded FCM command (commandId + type) for execution.
 *
 * NOTE: this is a Task 4 placeholder seam. The full implementation —
 * backed by `RecordingManager` and `ApiService.updateCommand`, per the plan's
 * Task 5 ("Recording lifecycle") — is not implemented yet. [RecorderFcmService]
 * depends on this object so it compiles and can be wired end-to-end now;
 * Task 5 is expected to replace this with the real `CommandExecutor` class
 * (constructed with `ApiService`, `RecordingManager`, and `RecordingUploader`)
 * and update the call site in `RecorderFcmService` accordingly.
 */
object CommandExecutor {
    suspend fun execute(commandId: String, type: String) {
        // TODO(Task 5): implement START_RECORDING / STOP_RECORDING handling,
        // reporting command state back via ApiService.updateCommand.
    }
}
