package tech.tequity.record.controller.ws

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Exercises [StatusSocketClient] against a real local WebSocket server (OkHttp's
 * [MockWebServer]), rather than mocking OkHttp's [okhttp3.WebSocket] directly, so these tests
 * verify real connection/parse/disconnect behavior.
 *
 * Runs under Robolectric so `org.json.JSONObject` (used by the production parser) has a real
 * implementation rather than the throwing android.jar stub used by plain JVM unit tests.
 */
@RunWith(RobolectricTestRunner::class)
class StatusSocketClientTest {

    /** Captures the server-side [WebSocket] once the client's upgrade completes, for pushing frames. */
    private class CapturingServerListener : WebSocketListener() {
        val opened = CountDownLatch(1)
        lateinit var serverSocket: WebSocket

        override fun onOpen(webSocket: WebSocket, response: Response) {
            serverSocket = webSocket
            opened.countDown()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // Echo the close frame back so the handshake completes and the client's onClosed
            // fires (mirrors StatusSocketClient's own onClosing handling).
            webSocket.close(code, reason)
        }
    }

    private fun awaitEvents(latch: CountDownLatch) {
        assertTrue("timed out waiting for event", latch.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `connect sends the token as a query parameter, not a header, on the upgrade request`() {
        // The real backend's WS server (backend/src/ws/wsServer.js) reads the auth token only
        // from a `token` query parameter on the upgrade request; it has no header fallback.
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "secret-token" }
        client.connect(onEvent = {}, onDisconnected = { disconnectedLatch.countDown() })

        awaitEvents(serverListener.opened)

        val recordedRequest = server.takeRequest(5, TimeUnit.SECONDS)
        assertTrue("expected an upgrade request to have been recorded", recordedRequest != null)
        assertEquals("/ws?token=secret-token", recordedRequest!!.path)
        assertTrue(
            "no Authorization header should be sent; the backend only reads the query param",
            recordedRequest.getHeader("Authorization") == null,
        )

        client.disconnect()
        awaitEvents(disconnectedLatch)
        server.shutdown()
    }

    @Test
    fun `connect delivers a parsed CommandUpdated event for a command_updated frame`() {
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val events = mutableListOf<StatusEvent>()
        val eventLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
        client.connect(
            onEvent = { events.add(it); eventLatch.countDown() },
            onDisconnected = { disconnectedLatch.countDown() },
        )

        awaitEvents(serverListener.opened)
        serverListener.serverSocket.send(
            """{"type":"command.updated","commandId":"c-1","state":"EXECUTED","failureReason":null}"""
        )
        awaitEvents(eventLatch)

        assertEquals(StatusEvent.CommandUpdated("c-1", "EXECUTED", null), events.first())

        client.disconnect()
        awaitEvents(disconnectedLatch)
        server.shutdown()
    }

    @Test
    fun `connect delivers a parsed RecordingCreated event for a recording_created frame`() {
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val events = mutableListOf<StatusEvent>()
        val eventLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
        client.connect(
            onEvent = { events.add(it); eventLatch.countDown() },
            onDisconnected = { disconnectedLatch.countDown() },
        )

        awaitEvents(serverListener.opened)
        serverListener.serverSocket.send(
            """{"type":"recording.created","recordingId":"r-1","status":"completed"}"""
        )
        awaitEvents(eventLatch)

        assertEquals(StatusEvent.RecordingCreated("r-1", "completed"), events.first())

        client.disconnect()
        awaitEvents(disconnectedLatch)
        server.shutdown()
    }

    @Test
    fun `connect delivers a parsed DeviceStatus event for a device_status frame`() {
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val events = mutableListOf<StatusEvent>()
        val eventLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
        client.connect(
            onEvent = { events.add(it); eventLatch.countDown() },
            onDisconnected = { disconnectedLatch.countDown() },
        )

        awaitEvents(serverListener.opened)
        serverListener.serverSocket.send("""{"type":"device.status","recorderOnline":true}""")
        awaitEvents(eventLatch)

        assertEquals(StatusEvent.DeviceStatus(true), events.first())

        client.disconnect()
        awaitEvents(disconnectedLatch)
        server.shutdown()
    }

    @Test
    fun `a malformed frame is ignored, not crashing and not invoking onEvent`() {
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val events = mutableListOf<StatusEvent>()
        val eventLatch = CountDownLatch(1)
        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
        client.connect(
            onEvent = { events.add(it); eventLatch.countDown() },
            onDisconnected = { disconnectedLatch.countDown() },
        )

        awaitEvents(serverListener.opened)
        serverListener.serverSocket.send("not json")

        // Follow the malformed frame with a well-formed one on the same connection: if the
        // malformed frame had crashed the listener or broken the connection, this would never
        // arrive.
        serverListener.serverSocket.send(
            """{"type":"device.status","recorderOnline":false}"""
        )
        awaitEvents(eventLatch)

        assertEquals(listOf(StatusEvent.DeviceStatus(false)), events)

        client.disconnect()
        awaitEvents(disconnectedLatch)
        server.shutdown()
    }

    @Test
    fun `onDisconnected fires when the server closes the connection`() {
        val server = MockWebServer()
        val serverListener = CapturingServerListener()
        server.enqueue(MockResponse().withWebSocketUpgrade(serverListener))
        server.start()

        val disconnectedLatch = CountDownLatch(1)
        val client = StatusSocketClient(server.url("/ws").toString()) { "tok" }
        client.connect(onEvent = {}, onDisconnected = { disconnectedLatch.countDown() })

        awaitEvents(serverListener.opened)
        serverListener.serverSocket.close(1000, "bye")

        awaitEvents(disconnectedLatch)

        server.shutdown()
    }
}
