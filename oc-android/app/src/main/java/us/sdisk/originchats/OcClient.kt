package us.sdisk.originchats

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min

data class OcMessage(
    val id: String,
    val channel: String,
    val user: String,
    val content: String
)

/** Connection lifecycle states exposed to the UI. */
sealed class OcConnectionState {
    data object Disconnected : OcConnectionState()
    data object Connecting : OcConnectionState()
    data object Connected : OcConnectionState()
    data object Authenticating : OcConnectionState()
    data object Ready : OcConnectionState()
}

/**
 * Thin wrapper around the OriginChats websocket protocol.
 * JSON only (no msgpack) — see docs/building-a-client.md if you want to add it later,
 * it's a ~5 line change (binaryType + a msgpack decode branch in onMessage).
 */
class OcClient(
    private val serverUrl: String,     // e.g. wss://sdisk.us:5613  or  ws://192.168.1.50:5613
    private val roturBase: String = "https://rotur.dev",
    listener: Callbacks
) {
    interface Callbacks {
        fun onConnectionStateChanged(state: OcConnectionState)
        fun onHandshake(serverName: String, validatorKey: String)
        fun onValidatorExchangeSuccess()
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
    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val lock = Any()
    @Volatile
    private var listener: Callbacks = listener

    private var socket: WebSocket? = null
    private var manualDisconnect = false
    private var reconnectAttempt = 0
    private var state: OcConnectionState = OcConnectionState.Disconnected
        set(value) {
            field = value
            listener.onConnectionStateChanged(value)
        }

    var validatorKey: String? = null
        private set

    val connectionState: OcConnectionState
        get() = synchronized(lock) { state }

    fun setCallbacks(callbacks: Callbacks) {
        listener = callbacks
        callbacks.onConnectionStateChanged(connectionState)
    }

    fun connect() {
        synchronized(lock) {
            if (state != OcConnectionState.Disconnected || socket != null) {
                return
            }
            manualDisconnect = false
            validatorKey = null
            reconnectHandler.removeCallbacksAndMessages(null)
            state = OcConnectionState.Connecting
            openSocketLocked()
        }
    }

    fun disconnect() {
        val socketToClose = synchronized(lock) {
            manualDisconnect = true
            reconnectHandler.removeCallbacksAndMessages(null)
            reconnectAttempt = 0
            validatorKey = null
            val currentSocket = socket
            socket = null
            state = OcConnectionState.Disconnected
            currentSocket
        }
        socketToClose?.close(1000, "bye")
    }

    /** Step 3: exchange the token you got back from Rotur for a validator, then send auth. */
    fun authenticateWithToken(token: String) {
        val key = validatorKey ?: run {
            listener.onError("no validator_key yet — handshake hasn't arrived")
            return
        }
        synchronized(lock) {
            if (state != OcConnectionState.Connected) {
                listener.onError("not ready to authenticate")
                return
            }
            state = OcConnectionState.Authenticating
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
                        listener.onValidatorExchangeSuccess()
                        send(JSONObject().put("cmd", "auth").put("validator", validator))
                    } else {
                        synchronized(lock) { state = OcConnectionState.Connected }
                        listener.onAuthError("generate_validator returned no validator: $body")
                    }
                }
            } catch (e: Exception) {
                synchronized(lock) { state = OcConnectionState.Connected }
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

    private fun openSocketLocked() {
        val request = Request.Builder().url(serverUrl).build()
        socket = http.newWebSocket(request, wsListener)
    }

    private fun scheduleReconnect() {
        val delayMillis = min(30_000L, 1_000L shl reconnectAttempt.coerceAtMost(5))
        reconnectAttempt++
        state = OcConnectionState.Connecting
        reconnectHandler.postDelayed({
            synchronized(lock) {
                if (!manualDisconnect && state == OcConnectionState.Connecting && socket == null) {
                    openSocketLocked()
                }
            }
        }, delayMillis)
    }

    private val wsListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            synchronized(lock) {
                if (webSocket == socket) {
                    reconnectAttempt = 0
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                handle(JSONObject(text))
            } catch (e: Exception) {
                Log.e("OcClient", "bad frame: $text", e)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(lock) {
                if (webSocket == socket) {
                    socket = null
                    validatorKey = null
                    state = OcConnectionState.Disconnected
                }
            }
            listener.onConnectionClosed()
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val shouldReconnect = synchronized(lock) {
                if (webSocket != socket) {
                    false
                } else {
                    socket = null
                    validatorKey = null
                    !manualDisconnect
                }
            }
            listener.onError(t.message ?: "socket failure")
            if (shouldReconnect) {
                synchronized(lock) { scheduleReconnect() }
            } else {
                synchronized(lock) { state = OcConnectionState.Disconnected }
                listener.onConnectionClosed()
            }
        }
    }

    private fun handle(data: JSONObject) {
        when (data.optString("cmd")) {
            "handshake" -> {
                val v = data.getJSONObject("val")
                validatorKey = v.getString("validator_key")
                synchronized(lock) { state = OcConnectionState.Connected }
                listener.onHandshake(v.getJSONObject("server").optString("name", "?"), validatorKey!!)
            }
            "auth_success" -> listener.onAuthSuccess()
            "auth_error" -> {
                synchronized(lock) { state = OcConnectionState.Connected }
                listener.onAuthError(data.optString("val", "unknown"))
            }
            "ready" -> {
                val user = data.optJSONObject("user")
                synchronized(lock) { state = OcConnectionState.Ready }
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
