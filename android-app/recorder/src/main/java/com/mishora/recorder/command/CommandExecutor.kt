package com.mishora.recorder.command

import android.util.Log
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import com.mishora.common.network.ApiService
import com.mishora.common.network.CommandUpdateRequest
import com.mishora.recorder.recording.RecordingManager
import com.mishora.recorder.recording.RecordingResult
import com.mishora.recorder.upload.RecordingUploader

private const val STATE_ACKNOWLEDGED = "ACKNOWLEDGED"
private const val STATE_EXECUTED = "EXECUTED"
private const val STATE_FAILED = "FAILED"

private const val TYPE_START_RECORDING = "START_RECORDING"
private const val TYPE_STOP_RECORDING = "STOP_RECORDING"

private const val TAG = "CommandExecutor"

internal const val REASON_REMOTE_CONTROL_NOT_ENABLED = "remote control not enabled"
internal const val REASON_NOT_RECORDING = "not recording"
internal const val REASON_ALREADY_RECORDING = "already recording"
internal const val REASON_UPLOAD_FAILED = "recording upload failed after all retries"

/**
 * Executes a decoded FCM command (commandId + type), reporting progress and the outcome back to
 * the backend via [ApiService.updateCommand]:
 * - `START_RECORDING`: refused with FAILED ("remote control not enabled") unless
 *   [isRemoteControlArmed] — i.e. the remote-control foreground service is running and its
 *   mandatory notification is visible. Otherwise ACKNOWLEDGED -> [recordingManager] starts ->
 *   EXECUTED on success, or FAILED (with a reason describing the failure) if starting throws.
 * - `STOP_RECORDING`: ACKNOWLEDGED -> [recordingManager] stops -> the result is handed to
 *   [uploader] -> EXECUTED if the upload succeeded, FAILED if it ultimately failed. FAILED
 *   ("not recording") if there was nothing to stop.
 * - Anything else: FAILED, reporting an unknown command type.
 *
 * Every entry point ([execute], [handleAutoStop], [handleDisarm]) is an exception boundary: any
 * [Exception] (other than [CancellationException], which is always rethrown so structured
 * concurrency keeps working) is reported as FAILED (best effort) and logged instead of being
 * allowed to propagate and crash the recorder process.
 *
 * Not thread-safe on its own: [activeStartCommandId] is plain mutable state. Production callers
 * must serialize calls — [CommandRuntime] does so with a single `Mutex` around every entry point.
 *
 * [outputFileFactory] is an injected seam for where recordings are written; it defaults to a
 * plain JVM temp file, which is enough for unit tests, but production wiring supplies a factory
 * bound to the real Android cache directory (see `CommandExecutorHolder`).
 */
class CommandExecutor(
    private val api: ApiService,
    private val recordingManager: RecordingManager,
    private val uploader: RecordingUploader,
    private val outputFileFactory: () -> File = { File.createTempFile("recording_", ".m4a") },
    private val isRemoteControlArmed: () -> Boolean,
    // Stops the recording foreground service (and removes its notification) when a START did NOT
    // result in an active recording. The service is started pre-emptively, synchronously, from the
    // FCM push handler (see CommandExecutorHolder.maybeBeginForegroundServiceForPush) so it can be
    // started within the high-priority-push allowlist window; this hook undoes that pre-start on
    // the paths where recording never actually began, so no orphan "recording" notification is
    // left showing with nothing being recorded. Default no-op for tests that don't care.
    private val endRecordingServiceOnFailedStart: () -> Unit = {}
) {
    // Guarded by CommandRuntime's mutex (see class doc).
    private var activeStartCommandId: String? = null

    suspend fun execute(commandId: String, type: String) {
        try {
            when (type) {
                TYPE_START_RECORDING -> executeStart(commandId)
                TYPE_STOP_RECORDING -> executeStop(commandId)
                else -> reportFailed(commandId, "unknown command type: $type")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Command $commandId ($type) failed", e)
            // If a START threw before a recording actually began, tear down any service the push
            // handler pre-started so no orphan "recording" notification lingers.
            if (type == TYPE_START_RECORDING && !recordingManager.isRecording) {
                endRecordingServiceOnFailedStart()
            }
            reportFailedBestEffort(commandId, "error executing $type: ${describe(e)}")
        }
    }

    private suspend fun executeStart(commandId: String) {
        // Consent gate: never start the microphone unless the user has remote control enabled
        // and the mandatory notification is actually visible.
        if (!isRemoteControlArmed()) {
            // The push handler may have pre-started the service; it isn't armed, so tear it down.
            endRecordingServiceOnFailedStart()
            reportFailed(commandId, REASON_REMOTE_CONTROL_NOT_ENABLED)
            return
        }
        reportAcknowledged(commandId)
        if (recordingManager.isRecording) {
            // Another recording is already in progress and owns the service — do NOT stop it.
            reportFailed(commandId, REASON_ALREADY_RECORDING)
            return
        }
        val outputFile = try {
            outputFileFactory()
        } catch (e: IOException) {
            endRecordingServiceOnFailedStart()
            reportFailed(commandId, "storage error starting recording: ${e.message}")
            return
        }
        try {
            recordingManager.start(outputFile)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            outputFile.delete()
            endRecordingServiceOnFailedStart()
            val reason = when (e) {
                is IOException -> "storage error starting recording: ${e.message}"
                is SecurityException -> "permission error starting recording: ${e.message}"
                else -> "error starting recording: ${describe(e)}"
            }
            reportFailed(commandId, reason)
            return
        }
        activeStartCommandId = commandId
        reportExecuted(commandId)
    }

    private suspend fun executeStop(commandId: String) {
        reportAcknowledged(commandId)
        val result = try {
            recordingManager.stop("command")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // RecordingManager clears its state even when MediaRecorder.stop() throws, so the
            // recording is over either way; there's just no usable file to upload.
            activeStartCommandId = null
            reportFailed(commandId, "error stopping recording: ${describe(e)}")
            return
        }
        if (result == null) {
            // Nothing was recording — or a concurrent auto-stop already won the race and will
            // upload/report via handleAutoStop. activeStartCommandId is deliberately left alone
            // in that case so the queued handleAutoStop can still attribute the upload.
            reportFailed(commandId, REASON_NOT_RECORDING)
            return
        }
        val startCommandId = activeStartCommandId.orEmpty()
        activeStartCommandId = null
        if (uploadAndCleanUp(result, startCommandId, commandId)) {
            reportExecuted(commandId)
        } else {
            reportFailed(commandId, REASON_UPLOAD_FAILED)
        }
    }

    /**
     * Invoked when [recordingManager] auto-stops a recording because the duration cap was
     * reached with no `STOP_RECORDING` command received. Uploads the result and reports the
     * outcome on the command that originally started the recording. A no-op if no recording is
     * currently tracked (nothing to report against).
     */
    suspend fun handleAutoStop(result: RecordingResult) {
        finishUntrackedStop(result, "auto-stop")
    }

    /**
     * Invoked when remote control is disarmed (the foreground service was stopped, or its
     * notification stopped being visible). [alreadyStopped] is the result of stopping the
     * recording synchronously at disarm time (null if nothing was recording then). If nothing
     * had been stopped yet, this also stops any recording a START that was in flight at disarm
     * time managed to begin before this ran (callers serialize this behind that START).
     */
    suspend fun handleDisarm(alreadyStopped: RecordingResult?, reason: String) {
        try {
            val result = alreadyStopped ?: recordingManager.stop(reason) ?: return
            finishUntrackedStop(result, "disarm")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop recording on disarm", e)
        }
    }

    private suspend fun finishUntrackedStop(result: RecordingResult, label: String) {
        val startCommandId = activeStartCommandId ?: return
        activeStartCommandId = null
        try {
            if (uploadAndCleanUp(result, startCommandId, null)) {
                reportExecuted(startCommandId)
            } else {
                // Note: the backend treats EXECUTED as terminal, so this is informational only
                // when the START was already reported EXECUTED; the failure is still logged.
                Log.w(TAG, "Upload after $label failed for start command $startCommandId")
                reportFailed(startCommandId, REASON_UPLOAD_FAILED)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Handling $label for $startCommandId failed", e)
            reportFailedBestEffort(startCommandId, "error after $label: ${describe(e)}")
        }
    }

    /** Uploads [result]; deletes the local file only once the upload is confirmed. */
    private suspend fun uploadAndCleanUp(
        result: RecordingResult,
        startCommandId: String,
        stopCommandId: String?
    ): Boolean {
        val uploaded = uploader.upload(result, startCommandId, stopCommandId)
        if (uploaded && !result.file.delete()) {
            Log.w(TAG, "Uploaded recording but could not delete ${result.file}")
        }
        return uploaded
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

    private suspend fun reportFailedBestEffort(commandId: String, reason: String) {
        try {
            reportFailed(commandId, reason)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Could not report FAILED for $commandId", e)
        }
    }

    private fun describe(e: Throwable): String = "${e.javaClass.simpleName}: ${e.message}"
}
