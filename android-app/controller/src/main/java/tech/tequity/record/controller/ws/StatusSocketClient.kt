package tech.tequity.record.controller.ws

import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONException
import org.json.JSONObject

/** Parsed live-status events pushed by the backend over the controller's status WebSocket. */
sealed class StatusEvent {
    data class CommandUpdated(val commandId: String, val state: String, val failureReason: String?) : StatusEvent()
    data class RecordingCreated(val recordingId: String, val status: String) : StatusEvent()
    data class DeviceStatus(val recorderOnline: Boolean) : StatusEvent()
}

/**
 * Connects to the backend's live-status WebSocket endpoint and delivers parsed [StatusEvent]s.
 *
 * Frames are JSON objects discriminated by a `type` field; unrecognized `type`s and malformed
 * (non-JSON) frames are silently ignored rather than crashing or invoking [StatusEvent] callbacks.
 *
 * Only the most recently [connect]ed socket is "current": callbacks from any other socket (one
 * replaced by a later [connect], or one this client closed itself via [disconnect]) are dropped.
 * `onDisconnected` receives the server's close code (`null` for a transport failure). In
 * particular a client-initiated [disconnect] never fires `onDisconnected` - that callback
 * means "the connection was lost", which drives the caller's polling/reconnect fallback, and must
 * not fire when the caller itself asked to shut down. Reconnection is left to the caller (see
 * [tech.tequity.record.controller.devicestatus.DeviceStatusViewModel]), which can simply call
 * [connect] again.
 */
open class StatusSocketClient(
    private val baseWsUrl: String,
    private val tokenProvider: () -> String?,
) {
    // Periodic pings make a silently dead connection (e.g. a network switch with no FIN) surface as
    // onFailure -> onDisconnected, so the caller's polling/reconnect fallback actually kicks in.
    // The backend's `ws` server answers pings automatically.
    private val client = OkHttpClient.Builder().pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS).build()

    private var webSocket: WebSocket? = null

    // Identifies the current connection attempt. Each [connect] makes a fresh token *before*
    // opening the socket (so even a callback racing the `newWebSocket` return is recognized), and
    // [disconnect] clears it. Written on the caller's thread, read from OkHttp's listener threads.
    @Volatile
    private var currentConnection: Any? = null

    open fun connect(
        onEvent: (StatusEvent) -> Unit,
        onDisconnected: (closeCode: Int?) -> Unit,
        onConnected: () -> Unit = {},
    ) {
        // The backend's WS server (backend/src/ws/wsServer.js) reads the auth token only from a
        // `token` query parameter on the upgrade request, not from an Authorization header.
        val urlBuilder = baseWsUrl.toHttpUrl().newBuilder()
        tokenProvider()?.let { token -> urlBuilder.setQueryParameter("token", token) }

        val request = Request.Builder().url(urlBuilder.build()).build()

        // Replacing a previous socket (e.g. a reconnect): detach it first so its own late
        // callbacks are ignored, then close it.
        disconnect()

        val connection = Any()
        currentConnection = connection
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                private fun isCurrent() = currentConnection === connection

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (isCurrent()) onConnected()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (isCurrent()) parseEvent(text)?.let(onEvent)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // Complete the close handshake so onClosed fires once it's done.
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    // `code` is the peer's close code, e.g. CLOSE_CODE_UNAUTHORIZED.
                    if (isCurrent()) onDisconnected(code)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (isCurrent()) onDisconnected(null)
                }
            },
        )
    }

    /**
     * Closes the current socket. Deliberately does NOT fire the `onDisconnected` callback passed
     * to [connect]: the socket is detached before it is closed, so its eventual `onClosed` is
     * ignored.
     */
    open fun disconnect() {
        currentConnection = null
        webSocket?.close(NORMAL_CLOSURE_CODE, null)
        webSocket = null
    }

    private fun parseEvent(text: String): StatusEvent? {
        val json = try {
            JSONObject(text)
        } catch (e: JSONException) {
            return null
        }

        return try {
            when (json.optString("type")) {
                "command.updated" -> StatusEvent.CommandUpdated(
                    commandId = json.getString("commandId"),
                    state = json.getString("state"),
                    failureReason = if (json.isNull("failureReason")) null else json.optString("failureReason"),
                )
                "recording.created" -> StatusEvent.RecordingCreated(
                    recordingId = json.getString("recordingId"),
                    status = json.getString("status"),
                )
                "device.status" -> StatusEvent.DeviceStatus(
                    recorderOnline = json.getBoolean("recorderOnline"),
                )
                else -> null
            }
        } catch (e: JSONException) {
            null
        }
    }

    companion object {
        /**
         * Close code the backend (backend/src/ws/wsServer.js) sends after the upgrade when the
         * token is missing or invalid. Note OkHttp's `onOpen` has already fired by then, since the
         * backend authenticates only after completing the upgrade.
         */
        const val CLOSE_CODE_UNAUTHORIZED = 4401

        private const val NORMAL_CLOSURE_CODE = 1000
        private const val PING_INTERVAL_SECONDS = 20L
    }
}
