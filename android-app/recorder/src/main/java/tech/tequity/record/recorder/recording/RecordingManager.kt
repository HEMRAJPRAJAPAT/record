package tech.tequity.record.recorder.recording

import android.media.MediaRecorder
import java.io.File

/**
 * Mandatory recording duration cap (design doc §8, confirmed with user): a recording that
 * receives no `STOP_RECORDING` command must still auto-stop rather than run indefinitely,
 * draining battery/storage. 2 hours = 7_200_000 ms.
 */
const val MAX_RECORDING_DURATION_MS = 7_200_000L // 2 hours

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
 * [checkAutoStop] must be invoked periodically by the caller (e.g. from a foreground-service
 * timer loop) while a recording is in progress; this class does not run its own background timer
 * so that its auto-stop behavior stays fully deterministic and test-driven.
 */
class RecordingManager(
    private val recorderFactory: () -> MediaRecorder,
    private val clock: () -> Long,
    private val onAutoStop: (RecordingResult) -> Unit
) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAt: Long = 0L

    val isRecording: Boolean
        get() = recorder != null

    /**
     * Starts recording to [outputFile]. Throws [java.io.IOException] if the recorder cannot be
     * prepared/started (e.g. insufficient storage) and [SecurityException] if the `RECORD_AUDIO`
     * permission has been revoked; callers (see `CommandExecutor`) are expected to catch both.
     */
    fun start(outputFile: File) {
        check(!isRecording) { "start() called while already recording" }

        val newRecorder = recorderFactory()
        newRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        newRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        newRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        newRecorder.setOutputFile(outputFile.absolutePath)
        newRecorder.prepare()
        newRecorder.start()

        recorder = newRecorder
        this.outputFile = outputFile
        startedAt = clock()
    }

    /** Stops the current recording and returns the result tagged with [reason]. */
    fun stop(reason: String): RecordingResult {
        val currentRecorder = checkNotNull(recorder) { "stop() called while not recording" }
        val currentFile = checkNotNull(outputFile)

        currentRecorder.stop()
        currentRecorder.release()

        val durationMs = clock() - startedAt
        val result = RecordingResult(currentFile, durationMs, reason)

        recorder = null
        outputFile = null

        return result
    }

    /**
     * Stops the recording with reason "duration limit reached" and notifies [onAutoStop] if
     * [MAX_RECORDING_DURATION_MS] has elapsed since [start]. A no-op if not currently recording
     * or if the cap has not yet been reached. Must be driven by the caller (see class doc).
     */
    fun checkAutoStop() {
        if (!isRecording) return
        if (clock() - startedAt < MAX_RECORDING_DURATION_MS) return

        val result = stop("duration limit reached")
        onAutoStop(result)
    }
}
