package us.sdisk.originchats

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class OcMessage(
    val id: String,
    val channel: String,
    val user: String,
    val content: String
)

/**
 * Thin wrapper around the OriginChats websocket protocol.
 * JSON only (no msgpack) — see docs/building-a-client.md if you want to add it later,
 * it's a ~5 line change (binaryType + a msgpack decode branch in onMessage).
 */
class OcClient(
    private val serverUrl: String,     // e.g. wss://sdisk.us:5613  or  ws://192.168.1.50:5613
    private val roturBase: String = "https://rotur.dev",
    private val listener: Callbacks
) {
    interface Callbacks {
        fun onHandshake(serverName: String, validatorKey: String)
        fun onAuthSuccess()
        fun onAuthError(reason: String)
        fun onReady(username: String)
        fun onChannels(channels: List<String>)
        fun onMessageNew(channel: String, msg: OcMessage)
        fun onRateLimited(millis: Long)
        fun onError(reason: String)
        fun onConnectionClosed()
    }

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var socket: WebSocket? = null
    var validatorKey: String? = null
        private set

    fun connect() {
        val request = Request.Builder().url(serverUrl).build()
        socket = http.newWebSocket(request, wsListener)
    }

    fun disconnect() {
        socket?.close(1000, "bye")
        socket = null
    }

    /** Step 3: exchange the token you got back from Rotur for a validator, then send auth. */
    fun authenticateWithToken(token: String) {
        val key = validatorKey ?: run {
            listener.onError("no validator_key yet — handshake hasn't arrived")
            return
        }
        Thread {
            try {
                val url = okhttp3.HttpUrl.parse("$roturBase/generate_validator")
                    ?.newBuilder()
                    ?.addQueryParameter("auth", token)
                    ?.addQueryParameter("key", key)
                    ?.build()
                    ?: throw IllegalStateException("bad rotur base url")

                val req = Request.Builder().url(url).build()
                http.newCall(req).execute().use { resp: Response ->
                    val body = resp.body?.string() ?: "{}"
                    val validator = JSONObject(body).optString("validator", null)
                    if (validator != null) {
                        send(JSONObject().put("cmd", "auth").put("validator", validator))
                    } else {
                        listener.onAuthError("generate_validator returned no validator: $body")
                    }
                }
            } catch (e: Exception) {
                listener.onAuthError(e.message ?: "validator exchange failed")
            }
        }.start()
    }

    fun getChannels() = send(JSONObject().put("cmd", "channels_get"))

    fun getUnreads() = send(JSONObject().put("cmd", "unreads_get"))

    fun sendMessage(channel: String, content: String) = send(
        JSONObject()
            .put("cmd", "message_new")
            .put("channel", channel)
            .put("content", content)
    )

    fun sendTyping(channel: String) = send(
        JSONObject().put("cmd", "typing").put("channel", channel)
    )

    fun ackRead(channel: String) = send(
        JSONObject().put("cmd", "unreads_ack").put("channel", channel)
    )

    private fun send(obj: JSONObject): Boolean {
        val s = socket ?: run {
            listener.onError("not connected")
            return false
        }
        return s.send(obj.toString())
    }

    private val wsListener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                handle(JSONObject(text))
            } catch (e: Exception) {
                Log.e("OcClient", "bad frame: $text", e)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            listener.onConnectionClosed()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            listener.onError(t.message ?: "socket failure")
        }
    }

    private fun handle(data: JSONObject) {
        when (data.optString("cmd")) {
            "handshake" -> {
                val v = data.getJSONObject("val")
                validatorKey = v.getString("validator_key")
                listener.onHandshake(v.getJSONObject("server").optString("name", "?"), validatorKey!!)
            }
            "auth_success" -> listener.onAuthSuccess()
            "auth_error" -> listener.onAuthError(data.optString("val", "unknown"))
            "ready" -> {
                val user = data.optJSONObject("user")
                listener.onReady(user?.optString("username", "?") ?: "?")
            }
            "channels_get" -> {
                val arr = data.optJSONArray("channels") ?: JSONArray()
                val names = (0 until arr.length()).map { arr.getString(it) }
                listener.onChannels(names)
            }
            "message_new" -> {
                if (data.optBoolean("global", true)) {
                    val m = data.getJSONObject("message")
                    listener.onMessageNew(
                        data.optString("channel", ""),
                        OcMessage(
                            id = m.optString("id", ""),
                            channel = data.optString("channel", ""),
                            user = m.optString("user", "?"),
                            content = m.optString("content", "")
                        )
                    )
                }
            }
            "rate_limit" -> listener.onRateLimited(data.optLong("length", 1000))
            "error" -> listener.onError(data.optString("val", "unknown error"))
        }
    }
}
