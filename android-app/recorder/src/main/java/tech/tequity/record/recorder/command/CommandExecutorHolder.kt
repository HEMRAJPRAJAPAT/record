package tech.tequity.record.recorder.command

import android.content.Context
import android.media.MediaRecorder
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import tech.tequity.record.common.network.ApiClient
import tech.tequity.record.recorder.pairing.AndroidTokenStore
import tech.tequity.record.recorder.recording.RecordingManager
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.upload.RecordingUploader

/**
 * TODO(task-8): base URL and DI wiring will be finalized when the app is fully wired together;
 * this placeholder mirrors the ones in [tech.tequity.record.recorder.MainActivity] and
 * [tech.tequity.record.recorder.service.RemoteControlForegroundService].
 */
private const val BACKEND_BASE_URL = "https://record.tequity.tech/"

/**
 * Lazily constructs and caches the single, real [CommandExecutor] used in production.
 *
 * [tech.tequity.record.recorder.fcm.RecorderFcmService] is a manifest-registered `Service`, so it
 * has no constructor injection available; this object is the minimal wiring seam that gives it a
 * real [CommandExecutor] (backed by a real [tech.tequity.record.common.network.ApiService],
 * [RecordingManager], and [RecordingUploader]) without introducing a full DI framework.
 */
object CommandExecutorHolder {

    @Volatile
    private var instance: CommandExecutor? = null

    fun get(context: Context): CommandExecutor =
        instance ?: synchronized(this) {
            instance ?: build(context.applicationContext).also { instance = it }
        }

    private fun build(appContext: Context): CommandExecutor {
        val tokenStore = AndroidTokenStore(appContext)
        val api = ApiClient.create(BACKEND_BASE_URL) { tokenStore.get() }

        val autoStopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var executorRef: CommandExecutor? = null

        val recordingManager = RecordingManager(
            recorderFactory = { MediaRecorder() },
            clock = { System.currentTimeMillis() },
            onAutoStop = { result: RecordingResult ->
                autoStopScope.launch { executorRef?.handleAutoStop(result) }
            },
            // Reuses the same scope that drives onAutoStop's own dispatch, so the periodic
            // 2-hour-cap check (see RecordingManager.start/checkAutoStop) actually runs in
            // production rather than requiring some other component to remember to call
            // checkAutoStop() on a timer of its own.
            scope = autoStopScope
        )

        val executor = CommandExecutor(
            api = api,
            recordingManager = recordingManager,
            // TODO(task-6): replace with the real, retry/backoff-backed implementation of the
            // RecordingUploader interface (named e.g. RetryingRecordingUploader, NOT
            // "RecordingUploader" itself — see upload/RecordingUploader.kt's naming-decision
            // note) once it exists.
            uploader = NoopRecordingUploader,
            outputFileFactory = { File.createTempFile("recording_", ".m4a", appContext.cacheDir) }
        )
        executorRef = executor
        return executor
    }
}

/**
 * TODO(task-6): placeholder [RecordingUploader] used only until the real, retry/backoff-backed
 * implementation lands. Always reports failure so a recording is never silently treated as
 * uploaded.
 */
private object NoopRecordingUploader : RecordingUploader {
    override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean {
        return false
    }
}
