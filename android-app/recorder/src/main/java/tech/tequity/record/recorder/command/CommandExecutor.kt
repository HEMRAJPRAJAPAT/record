package tech.tequity.record.recorder.command

import java.io.File
import java.io.IOException
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.CommandUpdateRequest
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.upload.RecordingUploader

private const val STATE_ACKNOWLEDGED = "ACKNOWLEDGED"
private const val STATE_EXECUTED = "EXECUTED"
private const val STATE_FAILED = "FAILED"

private const val TYPE_START_RECORDING = "START_RECORDING"
private const val TYPE_STOP_RECORDING = "STOP_RECORDING"

/**
 * Executes a decoded FCM command (commandId + type), reporting progress and the outcome back to
 * the backend via [ApiService.updateCommand]:
 * - `START_RECORDING`: ACKNOWLEDGED -> [recordingManager] starts -> EXECUTED on success, or
 *   FAILED (with a reason describing whether it was a storage or a permission problem) if
 *   starting throws.
 * - `STOP_RECORDING`: ACKNOWLEDGED -> [recordingManager] stops -> the result (if any — a
 *   concurrent auto-stop may have already stopped and uploaded it first, in which case
 *   `recordingManager.stop` returns `null`; see its doc) is handed to [uploader] -> EXECUTED.
 * - Anything else: FAILED, reporting an unknown command type.
 *
 * [outputFileFactory] is an injected seam for where recordings are written; it defaults to a
 * plain JVM temp file, which is enough for unit tests, but production wiring should supply a
 * factory bound to a real Android cache directory (see the class doc for why this exists as an
 * optional 4th constructor parameter rather than a required one — this keeps the 3-arg
 * constructor from the plan's brief, and the `CommandExecutorTest`s that call it, unchanged).
 */
class CommandExecutor(
    private val api: ApiService,
    private val recordingManager: RecordingManager,
    private val uploader: RecordingUploader,
    private val outputFileFactory: () -> File = { File.createTempFile("recording_", ".m4a") }
) {
    private var activeStartCommandId: String? = null

    suspend fun execute(commandId: String, type: String) {
        when (type) {
            TYPE_START_RECORDING -> executeStart(commandId)
            TYPE_STOP_RECORDING -> executeStop(commandId)
            else -> reportFailed(commandId, "unknown command type: $type")
        }
    }

    private suspend fun executeStart(commandId: String) {
        reportAcknowledged(commandId)
        try {
            recordingManager.start(outputFileFactory())
            activeStartCommandId = commandId
            reportExecuted(commandId)
        } catch (e: IOException) {
            reportFailed(commandId, "storage error starting recording: ${e.message}")
        } catch (e: SecurityException) {
            reportFailed(commandId, "permission error starting recording: ${e.message}")
        }
    }

    private suspend fun executeStop(commandId: String) {
        reportAcknowledged(commandId)
        val result = recordingManager.stop("command")
        // result is null only if a concurrent auto-stop already won the race and stopped (and
        // will itself upload via handleAutoStop) — in that case there's nothing left to upload
        // here, but the STOP_RECORDING command itself still completed successfully (the
        // recording is, either way, now stopped), so it's still reported EXECUTED below.
        if (result != null) {
            uploader.upload(result, activeStartCommandId.orEmpty(), commandId)
        }
        activeStartCommandId = null
        reportExecuted(commandId)
    }

    /**
     * Invoked when [recordingManager] auto-stops a recording because [MAX_RECORDING_DURATION_MS]
     * was reached with no `STOP_RECORDING` command received. Mirrors [executeStop]: hands the
     * result to [uploader] and reports EXECUTED on the command that originally started the
     * recording. A no-op if no recording is currently tracked (nothing to report against).
     *
     * This is not itself exercised by the plan's brief tests for `CommandExecutor` (auto-stop is
     * owned by `RecordingManager.checkAutoStop`); it exists so that production wiring of
     * `RecordingManager`'s `onAutoStop` callback (see `CommandExecutorHolder`) has a correct,
     * symmetrical place to report the auto-stopped recording back to the backend.
     */
    suspend fun handleAutoStop(result: RecordingResult) {
        val startCommandId = activeStartCommandId ?: return
        uploader.upload(result, startCommandId, null)
        activeStartCommandId = null
        reportExecuted(startCommandId)
    }

    private suspend fun reportAcknowledged(commandId: String) {
        api.updateCommand(commandId, CommandUpdateRequest(state = STATE_ACKNOWLEDGED))
    }

    private suspend fun reportExecuted(commandId: String) {
        api.updateCommand(commandId, CommandUpdateRequest(state = STATE_EXECUTED))
    }

    private suspend fun reportFailed(commandId: String, reason: String) {
        api.updateCommand(commandId, CommandUpdateRequest(state = STATE_FAILED, failureReason = reason))
    }
}
