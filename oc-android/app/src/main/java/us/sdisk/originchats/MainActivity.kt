package us.sdisk.originchats

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Single-screen base client. Swap this out for a real nav graph / multiple
 * screens once you're past the "does the socket even work" stage.
 */
class MainActivity : ComponentActivity(), OcClient.Callbacks {

    private var client: OcClient? = null

    // UI state
    private val statusText = mutableStateOf("not connected")
    private val serverUrl = mutableStateOf("wss://sdisk.us:5613")
    private val validatorKeyState = mutableStateOf<String?>(null)
    private val loggedIn = mutableStateOf(false)
    private val username = mutableStateOf<String?>(null)
    private val channels = mutableStateOf<List<String>>(emptyList())
    private val currentChannel = mutableStateOf("general")
    private val messages = mutableStateOf<List<OcMessage>>(emptyList())
    private val draft = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
            statusText.value = "got token, exchanging for validator..."
            client?.authenticateWithToken(token)
        }
    }

    private fun connect() {
        statusText.value = "connecting..."
        val c = OcClient(serverUrl.value, listener = this)
        client = c
        c.connect()
    }

    // ---- OcClient.Callbacks — these can fire on a background thread, hop to UI ----

    override fun onHandshake(serverName: String, validatorKey: String) {
        runOnUiThread {
            statusText.value = "connected to $serverName"
            validatorKeyState.value = validatorKey
        }
    }

    override fun onAuthSuccess() {
        runOnUiThread { statusText.value = "auth ok, waiting for ready..." }
    }

    override fun onAuthError(reason: String) {
        runOnUiThread { statusText.value = "auth error: $reason" }
    }

    override fun onReady(username: String) {
        runOnUiThread {
            this.username.value = username
            loggedIn.value = true
            statusText.value = "logged in as $username"
            client?.getChannels()
        }
    }

    override fun onChannels(channels: List<String>) {
        runOnUiThread {
            this.channels.value = channels
            if (channels.isNotEmpty() && currentChannel.value !in channels) {
                currentChannel.value = channels.first()
            }
        }
    }

    override fun onMessageNew(channel: String, msg: OcMessage) {
        runOnUiThread {
            if (channel == currentChannel.value) {
                messages.value = messages.value + msg
            }
        }
    }

    override fun onRateLimited(millis: Long) {
        runOnUiThread { statusText.value = "rate limited, wait ${millis}ms" }
    }

    override fun onError(reason: String) {
        runOnUiThread { statusText.value = "error: $reason" }
    }

    override fun onConnectionClosed() {
        runOnUiThread {
            statusText.value = "disconnected"
            loggedIn.value = false
        }
    }

    // ---- UI ----

    @Composable
    private fun AppScreen() {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Text("OriginChats", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(8.dp))
            Text(statusText.value, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(12.dp))

            if (!loggedIn.value) {
                OutlinedTextField(
                    value = serverUrl.value,
                    onValueChange = { serverUrl.value = it },
                    label = { Text("Server URL (wss://host:5613)") },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row {
                    Button(onClick = { connect() }) { Text("Connect") }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { AuthHelper.launchLogin(this@MainActivity) },
                        enabled = validatorKeyState.value != null
                    ) { Text("Login with Rotur") }
                }
            } else {
                // channel picker
                Row(Modifier.fillMaxWidth()) {
                    channels.value.forEach { ch ->
                        TextButton(onClick = {
                            currentChannel.value = ch
                            messages.value = emptyList()
                            client?.getUnreads()
                        }) { Text(if (ch == currentChannel.value) "[$ch]" else ch) }
                    }
                }

                Spacer(Modifier.height(8.dp))
                LazyColumn(Modifier.weight(1f)) {
                    items(messages.value) { m ->
                        Text("${m.user}: ${m.content}", modifier = Modifier.padding(vertical = 2.dp))
                    }
                }

                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OutlinedTextField(
                        value = draft.value,
                        onValueChange = { draft.value = it },
                        modifier = Modifier.weight(1f),
                        label = { Text("Message #${currentChannel.value}") }
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        if (draft.value.isNotBlank()) {
                            client?.sendMessage(currentChannel.value, draft.value)
                            draft.value = ""
                        }
                    }) { Text("Send") }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        client?.disconnect()
    }
}
