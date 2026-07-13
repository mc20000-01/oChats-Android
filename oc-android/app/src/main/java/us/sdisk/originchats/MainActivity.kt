package us.sdisk.originchats

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel

class MainViewModel : ViewModel() {
    var statusText by mutableStateOf("not connected")
    var serverUrl by mutableStateOf("wss://sdisk.us:5613")
    var connectionState by mutableStateOf<OcConnectionState>(OcConnectionState.Disconnected)
    var validatorKey by mutableStateOf<String?>(null)
    var pendingAuthToken by mutableStateOf<String?>(null)
    var loggedIn by mutableStateOf(false)
    var username by mutableStateOf<String?>(null)
    var channels by mutableStateOf<List<String>>(emptyList())
    var currentChannel by mutableStateOf("general")
    var messagesByChannel = mutableStateMapOf<String, List<OcMessage>>()
        private set
    val currentMessages: List<OcMessage>
        get() = messagesByChannel[currentChannel].orEmpty()
    var draft by mutableStateOf("")
    var client: OcClient? = null

    override fun onCleared() {
        client?.disconnect()
        client = null
    }
}

/**
 * Single-screen base client. Swap this out for a real nav graph / multiple
 * screens once you're past the "does the socket even work" stage.
 */
class MainActivity : ComponentActivity(), OcClient.Callbacks {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        viewModel.client?.setCallbacks(this)
        handleIntent(intent)

        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AppScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val token = AuthHelper.extractToken(intent?.data as Uri?)
        if (token != null) {
            viewModel.pendingAuthToken = token
            exchangePendingAuthTokenIfReady()
        }
    }

    private fun exchangePendingAuthTokenIfReady(): Boolean {
        val token = viewModel.pendingAuthToken ?: return false
        val client = viewModel.client
        return if (client != null && viewModel.validatorKey != null) {
            viewModel.statusText = "token received, exchanging validator..."
            client.authenticateWithToken(token)
            true
        } else {
            viewModel.statusText = "token received, waiting for connection..."
            false
        }
    }

    private fun connect() {
        val existingClient = viewModel.client
        if (existingClient != null && existingClient.connectionState != OcConnectionState.Disconnected) {
            existingClient.setCallbacks(this)
            viewModel.statusText = "using existing connection..."
            return
        }
        existingClient?.disconnect()
        viewModel.statusText = "connecting..."
        viewModel.loggedIn = false
        viewModel.username = null
        viewModel.validatorKey = null
        viewModel.channels = emptyList()
        viewModel.messagesByChannel.clear()
        if (viewModel.pendingAuthToken != null) {
            viewModel.statusText = "token received, waiting for connection..."
        }
        val c = OcClient(viewModel.serverUrl, listener = this)
        viewModel.client = c
        c.connect()
    }

    private fun disconnect() {
        viewModel.client?.disconnect()
        viewModel.client = null
    }

    // ---- OcClient.Callbacks — these can fire on a background thread, hop to UI ----

    override fun onConnectionStateChanged(state: OcConnectionState) {
        runOnUiThread {
            viewModel.connectionState = state
            if (state == OcConnectionState.Disconnected) {
                viewModel.loggedIn = false
            }
        }
    }

    override fun onHandshake(serverName: String, validatorKey: String) {
        runOnUiThread {
            viewModel.validatorKey = validatorKey
            if (!exchangePendingAuthTokenIfReady()) {
                viewModel.statusText = "connected to $serverName"
            }
        }
    }

    override fun onValidatorExchangeSuccess() {
        runOnUiThread {
            viewModel.pendingAuthToken = null
            viewModel.statusText = "validator exchanged, authenticating..."
        }
    }

    override fun onAuthSuccess() {
        runOnUiThread {
            viewModel.statusText = "auth ok, waiting for ready..."
        }
    }

    override fun onAuthError(error: OcError.AuthError) {
        runOnUiThread {
            viewModel.pendingAuthToken = null
            showError(error)
        }
    }

    override fun onReady(username: String) {
        runOnUiThread {
            viewModel.username = username
            viewModel.loggedIn = true
            viewModel.statusText = "logged in as $username"
            viewModel.client?.getChannels()
        }
    }

    override fun onChannels(channels: List<String>) {
        runOnUiThread {
            viewModel.channels = channels
            if (channels.isNotEmpty() && viewModel.currentChannel !in channels) {
                openChannel(channels.first())
            } else if (channels.isNotEmpty()) {
                openChannel(viewModel.currentChannel)
            }
        }
    }

    override fun onMessages(channel: String, messages: List<OcMessage>) {
        runOnUiThread {
            viewModel.messagesByChannel[channel] = mergeMessages(
                messages,
                viewModel.messagesByChannel[channel].orEmpty()
            )
            if (channel == viewModel.currentChannel) {
                viewModel.client?.ackRead(channel)
            }
        }
    }

    override fun onMessageNew(channel: String, msg: OcMessage) {
        runOnUiThread {
            viewModel.messagesByChannel[channel] = mergeMessages(
                viewModel.messagesByChannel[channel].orEmpty(),
                listOf(msg)
            )
            if (channel == viewModel.currentChannel) {
                viewModel.client?.ackRead(channel)
            }
        }
    }

    private fun openChannel(channel: String) {
        viewModel.currentChannel = channel
        viewModel.client?.getMessages(channel)
        viewModel.client?.ackRead(channel)
        viewModel.client?.getUnreads()
    }

    private fun mergeMessages(first: List<OcMessage>, second: List<OcMessage>): List<OcMessage> {
        val merged = mutableListOf<OcMessage>()
        fun add(message: OcMessage) {
            if (message.id.isBlank()) {
                merged += message
                return
            }
            val existingIndex = merged.indexOfFirst { it.id == message.id }
            if (existingIndex >= 0) {
                merged[existingIndex] = message
            } else {
                merged += message
            }
        }
        first.forEach(::add)
        second.forEach(::add)
        return merged
    }

    override fun onRateLimited(error: OcError.RateLimitError) {
        runOnUiThread { showError(error) }
    }

    override fun onError(error: OcError) {
        runOnUiThread { showError(error) }
    }

    private fun showError(error: OcError) {
        val (message, action) = error.toUserMessageAndAction()
        val debugDetails = if (BuildConfig.DEBUG) error.debugSummary() else null
        viewModel.statusText = buildString {
            append(message)
            append(" — ")
            append(action)
            if (!debugDetails.isNullOrBlank()) {
                append("\nDebug: ")
                append(debugDetails)
            }
        }
    }

    private fun OcError.toUserMessageAndAction(): Pair<String, String> = when (this) {
        is OcError.ConnectionError -> when (phase) {
            OcFailurePhase.BEFORE_HANDSHAKE -> "Could not reach the chat server" to "Check server URL"
            OcFailurePhase.DURING_AUTH -> "Connection dropped while signing in" to "Try login again"
            OcFailurePhase.AFTER_READY -> "Connection lost" to "Reconnect"
        }
        is OcError.AuthError -> "Login was not accepted" to "Try login again"
        is OcError.ProtocolError -> "The server sent an unreadable response" to "Check server URL"
        is OcError.RateLimitError -> "You are sending too quickly" to "Wait before sending"
        is OcError.ServerError -> "The chat server reported a problem" to "Try again"
    }

    private fun OcError.debugSummary(): String? = when (this) {
        is OcError.ConnectionError -> listOfNotNull("phase=$phase", rawDetails).joinToString("; ")
        is OcError.AuthError -> rawDetails
        is OcError.ProtocolError -> listOfNotNull(rawDetails, frame?.let { "frame=$it" }).joinToString("; ")
        is OcError.RateLimitError -> listOfNotNull("retryAfterMillis=$retryAfterMillis", rawDetails).joinToString("; ")
        is OcError.ServerError -> rawDetails
    }?.takeUnless { it.isBlank() }

    override fun onConnectionClosed() {
        runOnUiThread {
            viewModel.statusText = "disconnected"
            viewModel.loggedIn = false
        }
    }

    // ---- UI ----

    @Composable
    private fun AppScreen() {
        val isDisconnected = viewModel.connectionState == OcConnectionState.Disconnected
        val canLogin = viewModel.connectionState == OcConnectionState.Connected && viewModel.validatorKey != null
        val canSend = viewModel.connectionState == OcConnectionState.Ready && viewModel.draft.isNotBlank()

        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("OriginChats", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(viewModel.statusText, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))

            if (!viewModel.loggedIn) {
                OutlinedTextField(
                    value = viewModel.serverUrl,
                    onValueChange = { viewModel.serverUrl = it },
                    enabled = isDisconnected,
                    label = { Text("Server URL (wss://host:5613)") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    Button(onClick = { connect() }, enabled = isDisconnected) { Text("Connect") }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { disconnect() }, enabled = !isDisconnected) { Text("Disconnect") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { AuthHelper.launchLogin(this@MainActivity) },
                        enabled = canLogin
                    ) { Text("Login with Rotur") }
                }
            } else {
                // channel picker
                Row(Modifier.fillMaxWidth()) {
                    viewModel.channels.forEach { ch ->
                        TextButton(onClick = {
                            openChannel(ch)
                        }) { Text(if (ch == viewModel.currentChannel) "[$ch]" else ch) }
                    }
                }

                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f)) {
                    items(viewModel.currentMessages) { m ->
                        Text("${m.user}: ${m.content}", modifier = Modifier.padding(vertical = 2.dp))
                    }
                }

                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OutlinedTextField(
                        value = viewModel.draft,
                        onValueChange = { viewModel.draft = it },
                        modifier = Modifier.weight(1f),
                        enabled = viewModel.connectionState == OcConnectionState.Ready,
                        label = { Text("Message #${viewModel.currentChannel}") }
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            viewModel.client?.sendMessage(viewModel.currentChannel, viewModel.draft)
                            viewModel.draft = ""
                        },
                        enabled = canSend
                    ) { Text("Send") }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        viewModel.client?.setCallbacks(NoOpCallbacks)
    }
}


private object NoOpCallbacks : OcClient.Callbacks {
    override fun onConnectionStateChanged(state: OcConnectionState) = Unit
    override fun onHandshake(serverName: String, validatorKey: String) = Unit
    override fun onValidatorExchangeSuccess() = Unit
    override fun onAuthSuccess() = Unit
    override fun onAuthError(error: OcError.AuthError) = Unit
    override fun onReady(username: String) = Unit
    override fun onChannels(channels: List<String>) = Unit
    override fun onMessages(channel: String, messages: List<OcMessage>) = Unit
    override fun onMessageNew(channel: String, msg: OcMessage) = Unit
    override fun onRateLimited(error: OcError.RateLimitError) = Unit
    override fun onError(error: OcError) = Unit
    override fun onConnectionClosed() = Unit
}
