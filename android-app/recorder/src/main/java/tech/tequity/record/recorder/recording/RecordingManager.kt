package tech.tequity.record.recorder.recording

import android.media.MediaRecorder
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Mandatory recording duration cap (design doc §8, confirmed with user): a recording that
 * receives no `STOP_RECORDING` command must still auto-stop rather than run indefinitely,
 * draining battery/storage. 2 hours = 7_200_000 ms.
 */
const val MAX_RECORDING_DURATION_MS = 7_200_000L // 2 hours

/**
 * [MAX_RECORDING_DURATION_MS] in whole seconds; matches the backend's
 * `MAX_RECORDING_DURATION_SECONDS` upload validation cap exactly.
 */
const val MAX_RECORDING_DURATION_SECONDS = MAX_RECORDING_DURATION_MS / 1000

/** Default interval at which the background driver re-checks the duration cap. */
const val DEFAULT_AUTO_STOP_POLL_INTERVAL_MS = 30_000L

data class RecordingResult(val file: File, val durationMs: Long, val stopReason: String)

/**
 * Owns the lifecycle of a single audio recording backed by [MediaRecorder]: starting it,
 * stopping it (on an explicit command or because [MAX_RECORDING_DURATION_MS] was reached), and
 * reporting the outcome as a [RecordingResult].
 *
 * [recorderFactory] and [clock] are injected seams: [recorderFactory] lets tests substitute a
 * fake/Robolectric-shadowed `MediaRecorder` (and lets it simulate start-time failures, e.g.
 * [java.io.IOException] for insufficient storage or [SecurityException] for a revoked
 * `RECORD_AUDIO` permission, by throwing directly), and [clock] lets tests drive the
 * [MAX_RECORDING_DURATION_MS] auto-stop cap with virtual time instead of sleeping real time.
 *
 * [checkAutoStop] can be called directly (e.g. by a test, to assert the cap logic in isolation),
 * but in addition, [start] itself launches a periodic driver coroutine on [scope] that calls
 * [checkAutoStop] every [autoStopPollIntervalMs] for as long as recording continues, and is
 * cancelled by [stop]/auto-stop — so in production, nothing external needs to remember to poll:
 * a recording really does auto-stop on its own once the cap is reached. [scope] and
 * [autoStopPollIntervalMs] are additive, defaulted constructor parameters (beyond the plan
 * brief's 3-arg signature) precisely so this periodic behavior is both real in production and
 * independently testable with a virtual-time `TestScope` (see `RecordingManagerTest`), the same
 * pattern `HeartbeatScheduler` uses elsewhere in this module.
 *
 * Because the periodic driver runs on a genuine (potentially multi-threaded) [scope] in
 * production, a manual [stop] call (e.g. from a `STOP_RECORDING` command handled on another
 * thread) can race with the driver's own [checkAutoStop] right at the duration-cap boundary.
 * The "read current state, decide to stop, mutate state" sequence in both [stop] and
 * [checkAutoStop] is therefore a single atomic critical section (guarded by [lock]): whichever
 * caller gets there first performs the real [MediaRecorder.stop]/[MediaRecorder.release] and
 * gets a non-null [RecordingResult]/`onAutoStop` invocation; the loser sees the recording as
 * already stopped and is a safe no-op (`stop` returns `null` rather than throwing or
 * double-stopping the recorder).
 */
class RecordingManager(
    private val recorderFactory: () -> MediaRecorder,
    private val clock: () -> Long,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val autoStopPollIntervalMs: Long = DEFAULT_AUTO_STOP_POLL_INTERVAL_MS,
    /**
     * Notified with `true` when a recording starts and `false` when it ends (for any reason),
     * e.g. so the remote-control notification can say whether audio is being recorded right
     * now. Called while holding the internal lock, so it must be quick and must never call back
     * into this RecordingManager.
     */
    private val onRecordingStateChanged: (Boolean) -> Unit = {},
    private val onAutoStop: (RecordingResult) -> Unit
) {
    private val lock = Any()

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAt: Long = 0L
    private var autoStopPollJob: Job? = null

    val isRecording: Boolean
        get() = synchronized(lock) { recorder != null }

    /**
     * Starts recording to [outputFile]. Throws [java.io.IOException] if the recorder cannot be
     * prepared/started (e.g. insufficient storage) and [SecurityException] if the `RECORD_AUDIO`
     * permission has been revoked; callers (see `CommandExecutor`) are expected to catch both.
     *
     * Also starts the periodic auto-stop driver described in the class doc.
     */
    fun start(outputFile: File) {
        check(!isRecording) { "start() called while already recording" }

        val newRecorder = recorderFactory()
        try {
            newRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            newRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            newRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            newRecorder.setOutputFile(outputFile.absolutePath)
            newRecorder.prepare()
            newRecorder.start()
        } catch (e: Exception) {
            // Never leak a half-built MediaRecorder (it holds native resources and, once
            // prepared, the microphone): release it before propagating the failure.
            runCatching { newRecorder.release() }
            throw e
        }

        synchronized(lock) {
            recorder = newRecorder
            this.outputFile = outputFile
            startedAt = clock()
            // Assigned inside the same critical section as the state above so a concurrent
            // stop()/checkAutoStop() that runs between this method's state assignment and its
            // return can never observe a recording with no poll job (or race the job's own
            // `autoStopPollJob = null` cancellation against this assignment).
            autoStopPollJob = scope.launch {
                while (isActive) {
                    delay(autoStopPollIntervalMs)
                    checkAutoStop()
                    if (!isRecording) break
                }
            }
            onRecordingStateChanged(true)
        }
    }

    /**
     * Stops the current recording and returns the result tagged with [reason], or `null` if
     * there was nothing to stop — either nothing was recording, or a concurrent [checkAutoStop]
     * (see class doc) already won the race and stopped it first. Never throws for that reason;
     * callers should treat a `null` result as "already handled" rather than an error.
     */
    fun stop(reason: String): RecordingResult? = synchronized(lock) { stopLocked(reason) }

    /**
     * Stops the recording with reason "duration limit reached" and notifies [onAutoStop] if
     * [MAX_RECORDING_DURATION_MS] has elapsed since [start]. A no-op if not currently recording,
     * if the cap has not yet been reached, or if a concurrent [stop] already won the race (see
     * class doc). Called automatically by the periodic driver started in [start]; also safe (and
     * useful in tests) to call directly.
     */
    fun checkAutoStop() {
        val result = synchronized(lock) {
            if (recorder == null) return@synchronized null
            if (clock() - startedAt < MAX_RECORDING_DURATION_MS) return@synchronized null
            stopLocked("duration limit reached")
        }
        // Invoked outside the lock: onAutoStop is caller-supplied and may itself call back into
        // this RecordingManager (e.g. to start a new recording), which must not deadlock.
        if (result != null) {
            onAutoStop(result)
        }
    }

    /** Must only be called while holding [lock]. Returns `null` if nothing was recording. */
    private fun stopLocked(reason: String): RecordingResult? {
        val currentRecorder = recorder ?: return null
        val currentFile = outputFile ?: return null

        autoStopPollJob?.cancel()
        autoStopPollJob = null

        val durationMs = clock() - startedAt
        try {
            // MediaRecorder.stop() throws a RuntimeException if no valid audio was captured;
            // the recording is over either way, so always release and clear state, then let
            // the exception propagate to the caller (CommandExecutor reports it as FAILED).
            currentRecorder.stop()
        } finally {
            runCatching { currentRecorder.release() }
            recorder = null
            outputFile = null
            onRecordingStateChanged(false)
        }

        return RecordingResult(currentFile, durationMs, reason)
    }
}
