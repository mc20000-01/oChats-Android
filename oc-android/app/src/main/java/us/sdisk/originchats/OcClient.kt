package us.sdisk.originchats

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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

/** WebSocket failure phase for clearer connection diagnostics. */
enum class OcFailurePhase {
    BEFORE_HANDSHAKE,
    DURING_AUTH,
    AFTER_READY
}

/** Structured client errors. rawDetails is intended for logs/debug UI only. */
sealed class OcError(open val rawDetails: String? = null) {
    data class ConnectionError(
        val phase: OcFailurePhase,
        override val rawDetails: String? = null
    ) : OcError(rawDetails)

    data class AuthError(override val rawDetails: String? = null) : OcError(rawDetails)

    data class ProtocolError(
        val frame: String? = null,
        override val rawDetails: String? = null
    ) : OcError(rawDetails)

    data class RateLimitError(
        val retryAfterMillis: Long,
        override val rawDetails: String? = null
    ) : OcError(rawDetails)

    data class ServerError(override val rawDetails: String? = null) : OcError(rawDetails)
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
        fun onAuthError(error: OcError.AuthError)
        fun onReady(username: String)
        fun onChannels(channels: List<String>)
        fun onMessages(channel: String, messages: List<OcMessage>)
        fun onMessageNew(channel: String, msg: OcMessage)
        fun onRateLimited(error: OcError.RateLimitError)
        fun onError(error: OcError)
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
            listener.onError(OcError.ConnectionError(OcFailurePhase.BEFORE_HANDSHAKE, "no validator_key yet — handshake hasn't arrived"))
            return
        }
        synchronized(lock) {
            if (state != OcConnectionState.Connected) {
                listener.onError(OcError.AuthError("not ready to authenticate"))
                return
            }
            state = OcConnectionState.Authenticating
        }
        Thread {
            try {
                val url = "$roturBase/generate_validator".toHttpUrlOrNull()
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
                        listener.onAuthError(OcError.AuthError("generate_validator returned no validator: $body"))
                    }
                }
            } catch (e: Exception) {
                synchronized(lock) { state = OcConnectionState.Connected }
                listener.onAuthError(OcError.AuthError(e.message ?: "validator exchange failed"))
            }
        }.start()
    }

    fun getChannels() = send(JSONObject().put("cmd", "channels_get"))

    fun getMessages(channel: String) = send(
        JSONObject().put("cmd", "messages_get").put("channel", channel)
    )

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
            listener.onError(OcError.ConnectionError(currentFailurePhase(), "not connected"))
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

    private fun currentFailurePhase(): OcFailurePhase = synchronized(lock) { currentFailurePhaseLocked() }

    private fun currentFailurePhaseLocked(): OcFailurePhase = when (state) {
        OcConnectionState.Connecting -> OcFailurePhase.BEFORE_HANDSHAKE
        OcConnectionState.Connected,
        OcConnectionState.Authenticating -> OcFailurePhase.DURING_AUTH
        OcConnectionState.Ready -> OcFailurePhase.AFTER_READY
        OcConnectionState.Disconnected -> {
            if (validatorKey == null) OcFailurePhase.BEFORE_HANDSHAKE else OcFailurePhase.AFTER_READY
        }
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
                listener.onError(OcError.ProtocolError(frame = text, rawDetails = e.message ?: "bad frame"))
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
            val (shouldReconnect, phase) = synchronized(lock) {
                if (webSocket != socket) {
                    false to currentFailurePhaseLocked()
                } else {
                    val failurePhase = currentFailurePhaseLocked()
                    socket = null
                    validatorKey = null
                    !manualDisconnect to failurePhase
                }
            }
            val responseDetails = response?.let { "HTTP ${it.code}: ${it.message}" }
            val rawDetails = listOfNotNull(t.message, responseDetails).joinToString("; ").ifBlank { "socket failure" }
            listener.onError(OcError.ConnectionError(phase, rawDetails))
            if (shouldReconnect) {
                synchronized(lock) { scheduleReconnect() }
            } else {
                synchronized(lock) { state = OcConnectionState.Disconnected }
                listener.onConnectionClosed()
            }
        }
    }

    private fun JSONObject.toOcMessage(fallbackChannel: String): OcMessage = OcMessage(
        id = optString("id", ""),
        channel = optString("channel", fallbackChannel),
        user = optString("user", "?"),
        content = optString("content", "")
    )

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
                listener.onAuthError(OcError.AuthError(data.optString("val", "unknown")))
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
            "messages_get" -> {
                val valObj = data.optJSONObject("val")
                val channel = data.optString("channel", valObj?.optString("channel", "") ?: "")
                val arr = data.optJSONArray("messages")
                    ?: data.optJSONArray("val")
                    ?: valObj?.optJSONArray("messages")
                    ?: JSONArray()
                val messages = (0 until arr.length()).mapNotNull { index ->
                    arr.optJSONObject(index)?.toOcMessage(channel)
                }
                listener.onMessages(channel, messages)
            }
            "message_new" -> {
                if (data.optBoolean("global", true)) {
                    val channel = data.optString("channel", "")
                    listener.onMessageNew(channel, data.getJSONObject("message").toOcMessage(channel))
                }
            }
            "rate_limit" -> listener.onRateLimited(
                OcError.RateLimitError(
                    retryAfterMillis = data.optLong("length", 1000),
                    rawDetails = data.optString("val", null)
                )
            )
            "error" -> listener.onError(OcError.ServerError(data.optString("val", "unknown error")))
        }
    }
}
