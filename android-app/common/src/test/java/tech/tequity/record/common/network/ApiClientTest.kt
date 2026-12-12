package tech.tequity.record.common.network

import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApiClientTest {

    @Test
    fun `interceptor adds Authorization header when a token is stored`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"x","deviceToken":"y"}"""))
        val api = ApiClient.create(server.url("/").toString()) { "test-token" }
        runBlocking { api.registerDevice(RegisterRequest("recorder")) }
        val recorded = server.takeRequest()
        assertEquals("Bearer test-token", recorded.getHeader("Authorization"))
    }

    @Test
    fun `interceptor omits Authorization header when no token is stored`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"deviceId":"x","deviceToken":"y"}"""))
        val api = ApiClient.create(server.url("/").toString()) { null }
        runBlocking { api.registerDevice(RegisterRequest("recorder")) }
        val recorded = server.takeRequest()
        assertNull(recorded.getHeader("Authorization"))
    }

    // Guards the exact bug Task 3's review caught: Gson (no field-naming policy is configured in
    // ApiClient) only matches exact JSON field names, so CommandDto.id needs @SerializedName to
    // pick up the backend's `commandId` key (see backend/src/routes/commands.js). This deserializes
    // a real GET /api/commands/:id-shaped response through the real Retrofit+Gson stack, rather
    // than constructing a CommandDto directly, so it would have caught the original mismatch.
    @Test
    fun `getCommand deserializes the backend's commandId field into CommandDto's id`() {
        val server = MockWebServer()
        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                """{"commandId":"cmd-1","pairingId":"p-1","type":"START_RECORDING","state":"EXECUTED","failureReason":null,"createdAt":"2026-12-11T00:00:00Z","updatedAt":"2026-12-11T00:00:00Z","expiresAt":"2026-12-11T00:05:00Z"}"""
            )
        )
        val api = ApiClient.create(server.url("/").toString()) { "test-token" }
        val command = runBlocking { api.getCommand("cmd-1") }
        assertEquals("cmd-1", command.id)
        assertEquals("EXECUTED", command.state)
    }

    // Mirrors the CommandDto test above for the sibling bug the reviewer found: the backend's
    // POST /api/recordings response (backend/src/routes/recordings.js) serializes the id as
    // `recordingId`, a different shape than GET /api/recordings's `id` - this is why that response
    // has its own RecordingCreatedDto rather than reusing RecordingDto.
    @Test
    fun `uploadRecording deserializes the backend's recordingId field into RecordingCreatedDto's id`() {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"recordingId":"rec-1","status":"completed"}"""))
        val api = ApiClient.create(server.url("/").toString()) { "test-token" }

        val tempFile = File.createTempFile("api_client_test_", ".m4a").apply { deleteOnExit() }
        val created = runBlocking {
            api.uploadRecording(
                file = MultipartBody.Part.createFormData(
                    "file", tempFile.name, tempFile.asRequestBody("audio/mp4".toMediaTypeOrNull())
                ),
                startCommandId = "cmd-1".toRequestBody("text/plain".toMediaTypeOrNull()),
                stopCommandId = null,
                durationSeconds = "12".toRequestBody("text/plain".toMediaTypeOrNull()),
                stopReason = "command".toRequestBody("text/plain".toMediaTypeOrNull())
            )
        }

        assertEquals("rec-1", created.id)
        assertEquals("completed", created.status)
    }
}
