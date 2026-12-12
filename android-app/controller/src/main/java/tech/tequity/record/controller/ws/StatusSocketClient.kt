package tech.tequity.record.controller.ws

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
 */
open class StatusSocketClient(
    private val baseWsUrl: String,
    private val tokenProvider: () -> String?,
) {
    private val client = OkHttpClient()
    private var webSocket: WebSocket? = null

    open fun connect(onEvent: (StatusEvent) -> Unit, onDisconnected: () -> Unit) {
        // The backend's WS server (backend/src/ws/wsServer.js) reads the auth token only from a
        // `token` query parameter on the upgrade request, not from an Authorization header.
        val urlBuilder = baseWsUrl.toHttpUrl().newBuilder()
        tokenProvider()?.let { token -> urlBuilder.setQueryParameter("token", token) }

        val request = Request.Builder().url(urlBuilder.build()).build()

        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    parseEvent(text)?.let(onEvent)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // Complete the close handshake so onClosed fires once it's done.
                    webSocket.close(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    onDisconnected()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    onDisconnected()
                }
            },
        )
    }

    open fun disconnect() {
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

    private companion object {
        const val NORMAL_CLOSURE_CODE = 1000
    }
}
