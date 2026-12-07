package com.reaream.app.chat

import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import okhttp3.*
import java.util.concurrent.TimeUnit

data class ChatMessage(
    val id: String,
    val platform: ChatPlatform,
    val username: String,
    val message: String,
    val color: String? = null,
    val timestamp: Long = System.currentTimeMillis(),
    val badges: List<String> = emptyList(),
    val isAction: Boolean = false,
)

enum class ChatPlatform { TWITCH, YOUTUBE }

class ChatManager(
    private val reconnectDelayMs: Long = 5000,
    socketFactory: ((Request, WebSocketListener) -> WebSocket)? = null,
    private val logError: (String, Throwable) -> Unit = { message, error -> Log.e(TAG, message, error) },
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {

    private val scope = CoroutineScope(dispatcher + SupervisorJob())
    private val openSocket: (Request, WebSocketListener) -> WebSocket = socketFactory ?: run {
        val client = OkHttpClient.Builder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        client::newWebSocket
    }

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val lock = Any()
    private var twitchSocket: WebSocket? = null
    private var reconnectJob: Job? = null
    // Bumped by every connect and disconnect; callbacks and retries of an older session do nothing.
    private var session = 0

    fun connectTwitch(channel: String) {
        if (channel.isBlank()) return
        synchronized(lock) {
            closeCurrent()
            openTwitch(channel, ++session)
        }
    }

    private fun openTwitch(channel: String, mySession: Int) {
        val request = Request.Builder()
            .url("wss://irc-ws.chat.twitch.tv:443")
            .build()

        twitchSocket = openSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val current = synchronized(lock) { (session == mySession).also { if (it) _isConnected.value = true } }
                if (!current) {
                    webSocket.close(1000, "Disconnecting")
                    return
                }
                webSocket.send("CAP REQ :twitch.tv/tags twitch.tv/commands")
                webSocket.send("PASS SCHMOOPIIE")
                webSocket.send("NICK justinfan${(10000..99999).random()}")
                webSocket.send("JOIN #${channel.lowercase()}")
                Log.i(TAG, "Connected to Twitch chat: #$channel")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isCurrent(mySession)) return
                text.lines().filter { it.isNotBlank() }.forEach { line ->
                    if (line.startsWith("PING")) {
                        webSocket.send("PONG :tmi.twitch.tv")
                        return@forEach
                    }
                    TwitchMessageParser.parse(line)?.let { msg ->
                        addMessage(msg)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(lock) {
                    if (session != mySession) return
                    logError("Twitch chat error", t)
                    scheduleReconnect(channel, mySession)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // OkHttp reports onClosed only after this side has closed too; it rejects echoing codes like 1005.
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(lock) {
                    if (session != mySession) return
                    scheduleReconnect(channel, mySession)
                }
            }
        })
    }

    // Call with the lock held, for the current session only.
    private fun scheduleReconnect(channel: String, mySession: Int) {
        _isConnected.value = false
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            delay(reconnectDelayMs)
            synchronized(lock) {
                if (session == mySession) openTwitch(channel, mySession)
            }
        }
    }

    private fun isCurrent(mySession: Int): Boolean = synchronized(lock) { session == mySession }

    private fun closeCurrent() {
        session++
        reconnectJob?.cancel()
        reconnectJob = null
        twitchSocket?.close(1000, "Disconnecting")
        twitchSocket = null
        _isConnected.value = false
    }

    fun disconnect() {
        synchronized(lock) { closeCurrent() }
    }

    fun sendMessage(message: String) {
        twitchSocket?.send("PRIVMSG $message")
    }

    internal fun addMessage(message: ChatMessage) {
        _messages.update { (it + message).takeLast(MAX_MESSAGES) }
    }

    fun clearMessages() {
        _messages.value = emptyList()
    }

    fun release() {
        disconnect()
        scope.cancel()
    }

    companion object {
        private const val TAG = "ChatManager"
        internal const val MAX_MESSAGES = 200
    }
}
