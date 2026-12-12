package tech.tequity.record.common.network

import kotlinx.coroutines.runBlocking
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
}
