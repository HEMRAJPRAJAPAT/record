package tech.tequity.record.common.network

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import java.io.File
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.javaField
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Structural contract tests between the backend's JSON responses and the Android DTOs.
 *
 * This whole project has repeatedly hit one bug class: a DTO whose property names don't match the
 * keys the backend actually sends (`CommandDto.id` vs `commandId`, `RecordingDto` vs the upload
 * response's `recordingId`, the claim response's `recorderDeviceId` vs `counterpartDeviceId`,
 * `CommandDto.type` on an endpoint that never sends `type`). Gson never complains about any of
 * these: it silently leaves the property null, *even when Kotlin declares it non-null*. None are
 * casing differences, so no `FieldNamingPolicy` would catch them.
 *
 * For every JSON-returning endpoint, each test here serves one canonical example body through a
 * real [MockWebServer] and the real [ApiClient] (real Retrofit + Gson), then runs
 * [assertMatchesContract], which checks that:
 * 1. every DTO property's JSON key (its `@SerializedName`, else its name) is present in the body -
 *    this catches a renamed/missing key even on a *nullable* property (the claim-response bug);
 * 2. no property Kotlin declares non-null came back null.
 *
 * The example bodies are copied from the real backend's output: they were captured by running
 * the backend (`backend/src/app.js`, via supertest against a disposable local Postgres with
 * `backend/src/db/schema.sql` loaded) through register -> start pairing -> claim -> /me -> create
 * command -> get command -> patch command -> upload recording -> list recordings, with only the
 * ids/tokens/timestamps replaced by stable placeholders. Field sets match
 * `backend/src/routes/{devices,pairings,commands,recordings}.js`. When an endpoint's response
 * shape changes, update the body here from the real backend, not from the DTO.
 */
class ApiContractTest {

    private val server = MockWebServer().apply { start() }
    private val api = ApiClient.create(server.url("/").toString()) { "test-token" }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun serve(body: String, code: Int = 200) {
        server.enqueue(MockResponse().setResponseCode(code).setBody(body))
    }

    @Test
    fun `POST devices-register matches DeviceRegistration`() {
        val body = """{"deviceId":"11111111-1111-4111-8111-111111111111","deviceToken":"Vdl-3-rbUdrC9z9harbktmYsi5xJXZb00wdMbLmnjDo"}"""
        serve(body, 201)
        val dto = runBlocking { api.registerDevice(RegisterRequest("controller")) }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `POST pairings-start matches PairingCodeResponse`() {
        val body = """{"pairingCode":"551147","expiresAt":"2026-12-12T10:30:56.162Z"}"""
        serve(body, 201)
        val dto = runBlocking { api.startPairing() }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `POST pairings-claim matches PairingInfo`() {
        val body = """{"pairingId":"22222222-2222-4222-8222-222222222222","status":"active","counterpartDeviceId":"11111111-1111-4111-8111-111111111111"}"""
        serve(body)
        val dto = runBlocking { api.claimPairing(ClaimPairingRequest("551147")) }
        assertMatchesContract(body, dto)
        assertEquals("11111111-1111-4111-8111-111111111111", dto.counterpartDeviceId)
    }

    @Test
    fun `GET pairings-me matches PairingInfo`() {
        val body = """{"pairingId":"22222222-2222-4222-8222-222222222222","status":"active","counterpartDeviceId":"11111111-1111-4111-8111-111111111111"}"""
        serve(body)
        val dto = runBlocking { api.getMyPairing() }
        assertMatchesContract(body, dto)
        assertEquals("11111111-1111-4111-8111-111111111111", dto.counterpartDeviceId)
    }

    @Test
    fun `POST commands matches CommandCreatedDto, which has no type`() {
        val body = """{"commandId":"33333333-3333-4333-8333-333333333333","state":"PENDING","expiresAt":"2026-12-12T10:22:56.182Z"}"""
        serve(body, 201)
        val dto = runBlocking { api.createCommand(CreateCommandRequest("START_RECORDING")) }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `GET commands-id matches CommandDto, including type`() {
        val body = """{"commandId":"33333333-3333-4333-8333-333333333333","pairingId":"22222222-2222-4222-8222-222222222222","type":"START_RECORDING","state":"FAILED","failureReason":"no fcm_token registered for recorder","createdAt":"2026-12-12T10:20:56.182Z","updatedAt":"2026-12-12T10:20:56.185Z","expiresAt":"2026-12-12T10:22:56.182Z"}"""
        serve(body)
        val dto = runBlocking { api.getCommand("33333333-3333-4333-8333-333333333333") }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `PATCH commands-id matches CommandDto, including type`() {
        val body = """{"commandId":"44444444-4444-4444-8444-444444444444","pairingId":"22222222-2222-4222-8222-222222222222","type":"STOP_RECORDING","state":"DELIVERED","failureReason":null,"createdAt":"2026-12-12T10:20:56.195Z","updatedAt":"2026-12-12T10:20:56.197Z","expiresAt":"2026-12-12T10:22:56.195Z"}"""
        serve(body)
        val dto = runBlocking {
            api.updateCommand("44444444-4444-4444-8444-444444444444", CommandUpdateRequest("DELIVERED"))
        }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `POST recordings matches RecordingCreatedDto`() {
        val body = """{"recordingId":"55555555-5555-4555-8555-555555555555","status":"completed"}"""
        serve(body, 201)
        val tempFile = File.createTempFile("api_contract_test_", ".m4a").apply { deleteOnExit() }
        val dto = runBlocking {
            api.uploadRecording(
                file = MultipartBody.Part.createFormData(
                    "file", tempFile.name, tempFile.asRequestBody("audio/mp4".toMediaTypeOrNull())
                ),
                startCommandId = "33333333-3333-4333-8333-333333333333".toRequestBody("text/plain".toMediaTypeOrNull()),
                stopCommandId = null,
                durationSeconds = "12".toRequestBody("text/plain".toMediaTypeOrNull()),
                stopReason = "STOP_COMMAND".toRequestBody("text/plain".toMediaTypeOrNull())
            )
        }
        assertMatchesContract(body, dto)
    }

    @Test
    fun `GET recordings matches a list of RecordingDto`() {
        val element = """{"id":"55555555-5555-4555-8555-555555555555","status":"completed","durationSeconds":12,"stopReason":"STOP_COMMAND","createdAt":"2026-12-12T10:20:56.220Z"}"""
        serve("[$element]")
        val dtos = runBlocking { api.listRecordings() }
        assertEquals(1, dtos.size)
        assertMatchesContract(element, dtos.single())
    }

    // --- Self-tests for the helper, so a vacuous helper can't make every test above pass. ---

    private data class SampleDto(@SerializedName("wireId") val id: String, val label: String, val note: String?)

    @Test
    fun `helper rejects a body missing a non-null property's key`() {
        assertContractViolation("""{"wireId":"x","note":null}""", SampleDto("x", "y", null))
    }

    @Test
    fun `helper rejects a body missing a nullable property's key`() {
        assertContractViolation("""{"wireId":"x","label":"y"}""", SampleDto("x", "y", null))
    }

    @Test
    fun `helper rejects a non-null property that came back null`() {
        // Null out the non-null `label` behind Kotlin's back, exactly as Gson does (it bypasses the
        // constructor's null checks).
        val gsonStyleBroken = SampleDto("x", "y", null)
        SampleDto::class.java.getDeclaredField("label").apply { isAccessible = true }.set(gsonStyleBroken, null)
        assertContractViolation("""{"wireId":"x","label":null,"note":null}""", gsonStyleBroken)
    }

    @Test
    fun `helper accepts a matching body`() {
        assertMatchesContract("""{"wireId":"x","label":"y","note":null}""", SampleDto("x", "y", null))
    }

    private fun assertContractViolation(body: String, dto: Any) {
        try {
            assertMatchesContract(body, dto)
        } catch (e: AssertionError) {
            return
        }
        fail("expected a contract violation for $body")
    }
}

/**
 * Asserts that [dto] (deserialized from the JSON object [jsonBody]) honours the backend contract:
 * every property's JSON key is present in [jsonBody], and no property declared non-null in Kotlin
 * holds null. See [ApiContractTest].
 */
private fun assertMatchesContract(jsonBody: String, dto: Any) {
    val json: JsonObject = JsonParser.parseString(jsonBody).asJsonObject
    val properties = dto::class.memberProperties
    assertTrue("${dto::class.simpleName} has no properties to check", properties.isNotEmpty())

    val problems = mutableListOf<String>()
    for (property in properties) {
        val field = property.javaField ?: continue
        val jsonKey = field.getAnnotation(SerializedName::class.java)?.value ?: field.name
        if (!json.has(jsonKey)) {
            problems += "property '${property.name}' expects JSON key '$jsonKey', which the response doesn't contain"
        }
        field.isAccessible = true
        if (!property.returnType.isMarkedNullable && field.get(dto) == null) {
            problems += "non-null property '${property.name}' came back null"
        }
    }
    if (problems.isNotEmpty()) {
        throw AssertionError(
            "${dto::class.simpleName} doesn't match the response body $jsonBody:\n  " + problems.joinToString("\n  ")
        )
    }
}
