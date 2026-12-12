package tech.tequity.record.recorder.upload

import java.io.IOException
import kotlinx.coroutines.delay
import retrofit2.HttpException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.recorder.recording.MAX_RECORDING_DURATION_SECONDS
import tech.tequity.record.recorder.recording.RecordingResult

/**
 * Real [RecordingUploader] implementation, backed by [ApiService.uploadRecording]. Retries on
 * failure up to [backoff]'s `maxRetries` attempts total, waiting `initialDelayMs` (doubling after
 * each failed attempt) between attempts. Network failures ([IOException]) and server errors
 * (HTTP 5xx) are retried; client errors (HTTP 4xx) are not, since resending the identical request
 * can't succeed. Returns false once it gives up; the caller decides how to surface that.
 *
 * The reported `durationSeconds` is clamped to [MAX_RECORDING_DURATION_SECONDS]: the auto-stop
 * driver only checks the cap every ~30s (and a manual STOP can land just past it), so a capped
 * recording's measured duration can overshoot 7200s by a few seconds, which the backend's upload
 * validation would otherwise reject with a 400.
 *
 * Named `RetryingRecordingUploader` rather than `RecordingUploader` itself: see the naming
 * decision recorded in `RecordingUploader.kt`'s doc comment — `RecordingUploader` stays an
 * interface so it can keep being implemented by test doubles.
 */
class RetryingRecordingUploader(
    private val api: ApiService,
    private val backoff: BackoffPolicy = BackoffPolicy()
) : RecordingUploader {

    override suspend fun upload(result: RecordingResult, startCommandId: String, stopCommandId: String?): Boolean {
        var attempt = 0
        var delayMs = backoff.initialDelayMs
        while (attempt < backoff.maxRetries) {
            attempt++
            try {
                api.uploadRecording(
                    file = MultipartBody.Part.createFormData(
                        "file",
                        result.file.name,
                        result.file.asRequestBody("audio/mp4".toMediaTypeOrNull())
                    ),
                    startCommandId = startCommandId.toRequestBody("text/plain".toMediaTypeOrNull()),
                    stopCommandId = stopCommandId?.toRequestBody("text/plain".toMediaTypeOrNull()),
                    durationSeconds = reportedDurationSeconds(result).toString().toRequestBody("text/plain".toMediaTypeOrNull()),
                    stopReason = result.stopReason.toRequestBody("text/plain".toMediaTypeOrNull())
                )
                return true
            } catch (e: HttpException) {
                if (e.code() !in 500..599 || attempt >= backoff.maxRetries) {
                    return false
                }
                delay(delayMs)
                delayMs *= 2
            } catch (e: IOException) {
                if (attempt >= backoff.maxRetries) {
                    return false
                }
                delay(delayMs)
                delayMs *= 2
            }
        }
        return false
    }
}

/** Whole seconds of [result], never exceeding the backend's [MAX_RECORDING_DURATION_SECONDS]. */
internal fun reportedDurationSeconds(result: RecordingResult): Long =
    (result.durationMs / 1000).coerceIn(0L, MAX_RECORDING_DURATION_SECONDS)

