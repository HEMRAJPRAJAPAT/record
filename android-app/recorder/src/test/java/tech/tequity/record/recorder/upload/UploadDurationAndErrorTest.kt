package tech.tequity.record.recorder.upload

import java.io.File
import kotlinx.coroutines.test.runTest
import okhttp3.MultipartBody
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import tech.tequity.record.common.network.ApiService
import tech.tequity.record.common.network.RecordingDto
import tech.tequity.record.recorder.recording.MAX_RECORDING_DURATION_MS
import tech.tequity.record.recorder.recording.MAX_RECORDING_DURATION_SECONDS
import tech.tequity.record.recorder.recording.RecordingResult
import tech.tequity.record.recorder.testutil.RecordingFakeApi

private fun result(durationMs: Long, reason: String = "duration limit reached") =
    RecordingResult(File.createTempFile("upload_dur_", ".m4a").apply { deleteOnExit() }, durationMs, reason)

/** Covers the C6 duration clamp and non-retryable HTTP errors in [RetryingRecordingUploader]. */
class UploadDurationAndErrorTest {

    @Test
    fun `an auto-stop that overshoots the cap reports exactly the backend's maximum`() {
        // The poller fires every ~30s, so the cap can be detected up to ~29s late.
        assertEquals(7200L, MAX_RECORDING_DURATION_SECONDS)
        assertEquals(MAX_RECORDING_DURATION_SECONDS, reportedDurationSeconds(result(MAX_RECORDING_DURATION_MS + 29_999)))
        assertEquals(MAX_RECORDING_DURATION_SECONDS, reportedDurationSeconds(result(MAX_RECORDING_DURATION_MS)))
        assertEquals(12L, reportedDurationSeconds(result(12_345, "command")))
    }

    @Test
    fun `the clamped duration is what is actually sent`() = runTest {
        var sentDuration: String? = null
        val api = object : ApiService by RecordingFakeApi() {
            override suspend fun uploadRecording(
                file: MultipartBody.Part,
                startCommandId: RequestBody,
                stopCommandId: RequestBody?,
                durationSeconds: RequestBody,
                stopReason: RequestBody
            ): RecordingDto {
                sentDuration = Buffer().also { durationSeconds.writeTo(it) }.readUtf8()
                return RecordingDto("r-1", "completed", 7200, "duration limit reached", "2026-12-11T00:00:00Z")
            }
        }
        RetryingRecordingUploader(api).upload(result(MAX_RECORDING_DURATION_MS + 15_000), "cmd-1", null)
        assertEquals("7200", sentDuration)
    }

    @Test
    fun `a 4xx rejection is not retried and is reported as failure`() = runTest {
        var calls = 0
        val api = object : ApiService by RecordingFakeApi() {
            override suspend fun uploadRecording(
                file: MultipartBody.Part,
                startCommandId: RequestBody,
                stopCommandId: RequestBody?,
                durationSeconds: RequestBody,
                stopReason: RequestBody
            ): RecordingDto {
                calls++
                throw HttpException(Response.error<Any>(400, "{}".toResponseBody(null)))
            }
        }
        val ok = RetryingRecordingUploader(api, BackoffPolicy(maxRetries = 5, initialDelayMs = 1))
            .upload(result(1_000, "command"), "cmd-1", "cmd-2")
        assertFalse(ok)
        assertEquals(1, calls)
    }
}
