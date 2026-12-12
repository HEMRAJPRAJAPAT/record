package tech.tequity.record.recorder.command

import android.content.Context
import android.media.MediaRecorder
import androidx.annotation.VisibleForTesting
import java.io.File
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.recorder.BuildConfig
import tech.tequity.record.recorder.pairing.AndroidTokenStore
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.service.RemoteControlForegroundService
import tech.tequity.record.recorder.upload.RetryingRecordingUploader

/**
 * Lazily constructs and caches the single, process-wide [CommandRuntime] used in production
 * (real [CommandExecutor], [RecordingManager], uploader, process-lifetime scope, deduplicator and
 * command mutex — see [CommandRuntime]).
 *
 * [tech.tequity.record.recorder.fcm.RecorderFcmService] is a manifest-registered, short-lived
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
            onRecordingStateChanged = { recording ->
                RemoteControlForegroundService.updateRecordingState(appContext, recording)
            },
            onAutoStop = { result: RecordingResult -> runtimeRef?.dispatchAutoStop(result) }
        )

        val executor = CommandExecutor(
            api = api,
            recordingManager = recordingManager,
            uploader = RetryingRecordingUploader(api),
            outputFileFactory = { File.createTempFile("recording_", ".m4a", appContext.cacheDir) },
            isRemoteControlArmed = { RemoteControlForegroundService.isArmed(appContext) }
        )
        val runtime = CommandRuntime(executor, recordingManager, api, scope)
        runtimeRef = runtime
        return runtime
    }
}
