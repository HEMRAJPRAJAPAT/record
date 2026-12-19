package com.mishora.recorder.command

import android.content.Context
import android.media.MediaRecorder
import androidx.annotation.VisibleForTesting
import java.io.File
import com.mishora.common.network.ApiClient
import com.mishora.recorder.BuildConfig
import com.mishora.recorder.pairing.AndroidTokenStore
import com.mishora.recorder.recording.RecordingManager
import com.mishora.recorder.recording.RecordingResult
import com.mishora.recorder.service.RemoteControlForegroundService
import com.mishora.recorder.service.RemoteControlPreference
import com.mishora.recorder.upload.RetryingRecordingUploader

/**
 * Lazily constructs and caches the single, process-wide [CommandRuntime] used in production
 * (real [CommandExecutor], [RecordingManager], uploader, process-lifetime scope, deduplicator and
 * command mutex — see [CommandRuntime]).
 *
 * [com.mishora.recorder.fcm.RecorderFcmService] is a manifest-registered, short-lived
 * `Service` with no constructor injection; this object is the minimal wiring seam that gives it
 * state that outlives any one service instance, without introducing a full DI framework.
 */
object CommandExecutorHolder {

    @Volatile
    private var instance: CommandRuntime? = null

    fun get(context: Context): CommandRuntime =
        instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

    /**
     * Remote control was disarmed: stop and report any active recording. Doesn't build the
     * runtime if it doesn't exist yet — no runtime means no command ever ran, so nothing records.
     */
    fun onRemoteControlDisarmed(reason: String) {
        instance?.disarm(reason)
    }

    /**
     * MUST be called synchronously from [com.mishora.recorder.fcm.RecorderFcmService.onMessageReceived]
     * — before the command is handed off to [CommandRuntime.dispatch] for its normal async
     * handling — for a START_RECORDING push, and only then. Starting the microphone foreground
     * service this early, still synchronously inside the FCM delivery call, is what lets it
     * succeed even while the app has no visible UI: Android's background foreground-service-start
     * restriction is exempted during the short power-allowlist window granted for a HIGH-priority
     * FCM message (which is how the backend sends command pushes), and that exemption is tied to
     * actively handling the push — it is gone by the time an async-dispatched coroutine would get
     * around to it.
     *
     * Best-effort pre-checks (not a replacement for [CommandExecutor]'s own, authoritative gate)
     * so the service — and its "recording" notification — is never started for a push the async
     * path is about to reject anyway (already recording, a redelivered duplicate, or not armed).
     * Any residual race (e.g. disarmed between here and [CommandExecutor.executeStart]) is cleaned
     * up there via `endRecordingServiceOnFailedStart`.
     */
    fun maybeBeginForegroundServiceForPush(context: Context, commandId: String, type: String) {
        if (type != "START_RECORDING") return
        val appContext = context.applicationContext
        val runtime = get(appContext)
        if (runtime.isLikelyDuplicate(commandId)) return
        if (runtime.isRecording) return
        if (!RemoteControlPreference.isArmed(appContext)) return
        RemoteControlForegroundService.start(appContext)
    }

    @VisibleForTesting
    fun setForTesting(runtime: CommandRuntime?) {
        synchronized(this) { instance = runtime }
    }

    private fun build(appContext: Context): CommandRuntime {
        val tokenStore = AndroidTokenStore(appContext)
        val api = ApiClient.create(BuildConfig.BACKEND_BASE_URL) { tokenStore.get() }
        val scope = CommandRuntime.defaultScope()

        var runtimeRef: CommandRuntime? = null

        val recordingManager = RecordingManager(
            recorderFactory = { MediaRecorder() },
            clock = { System.currentTimeMillis() },
            // Reuses the runtime's process-lifetime scope (which has a last-resort exception
            // handler) to drive the periodic 2-hour-cap check.
            scope = scope,
            // The service is started pre-emptively by the push handler (see
            // maybeBeginForegroundServiceForPush) before the microphone turns on, so a START does
            // not start it here; this callback only needs to stop it when recording ends —
            // including the auto-stop and disarm paths, which never go through that pre-start.
            onRecordingStateChanged = { recording ->
                if (!recording) RemoteControlForegroundService.stop(appContext)
            },
            onAutoStop = { result: RecordingResult -> runtimeRef?.dispatchAutoStop(result) }
        )

        val executor = CommandExecutor(
            api = api,
            recordingManager = recordingManager,
            uploader = RetryingRecordingUploader(api),
            outputFileFactory = { File.createTempFile("recording_", ".m4a", appContext.cacheDir) },
            isRemoteControlArmed = { RemoteControlPreference.isArmed(appContext) },
            endRecordingServiceOnFailedStart = { RemoteControlForegroundService.stop(appContext) }
        )
        val runtime = CommandRuntime(executor, recordingManager, api, scope)
        runtimeRef = runtime
        return runtime
    }
}
