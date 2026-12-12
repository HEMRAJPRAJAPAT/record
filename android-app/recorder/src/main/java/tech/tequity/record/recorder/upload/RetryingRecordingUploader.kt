package tech.tequity.record.recorder.upload

import java.io.IOException
import kotlinx.coroutines.delay
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.recorder.recording.RecordingResult

/**
 * Real [RecordingUploader] implementation, backed by [ApiService.uploadRecording]. Retries on
 * failure up to [backoff]'s `maxRetries` attempts total, waiting `initialDelayMs` (doubling after
 * each failed attempt) between attempts.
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
                    durationSeconds = (result.durationMs / 1000).toString().toRequestBody("text/plain".toMediaTypeOrNull()),
                    stopReason = result.stopReason.toRequestBody("text/plain".toMediaTypeOrNull())
                )
                return true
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
