package com.reaream.app.streaming.ingest

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** Lifecycle of the listening server, so [RtmpIngestController] can be tested without sockets. */
interface RtmpIngestServerHandle {
    fun start()
    fun stop()
}

/**
 * Listens for RTMP publishers on [port] and forwards the events of one [RtmpServerSession] at a time.
 *
 * A connection takes over when it reaches `publish`, not when it connects, so a source that reconnects
 * after a Wi-Fi drop replaces its old socket at once while a connection that never publishes disturbs nothing.
 * Only the session that published last is reported; connections before `publish` and replaced ones are silent.
 * At most [MAX_WAITING_SESSIONS] connections wait for `publish`; one more closes the oldest of them,
 * and one that sends nothing for [PRE_PUBLISH_TIMEOUT_MS] is closed.
 */
class RtmpIngestServer internal constructor(
    private val port: Int,
    private val publishListener: RtmpPublishListener,
    private val callbacks: Callbacks,
    private val log: (String) -> Unit,
    private val prePublishTimeoutMs: Int,
    private val openServerSocket: () -> ServerSocket,
) : RtmpIngestServerHandle {
    constructor(
        port: Int,
        publishListener: RtmpPublishListener,
        callbacks: Callbacks,
        log: (String) -> Unit = {},
    ) : this(port, publishListener, callbacks, log, PRE_PUBLISH_TIMEOUT_MS, { ServerSocket() })

    interface Callbacks {
        fun onListening(port: Int) {}
        fun onClientConnected(remoteAddress: String) {}
        fun onClientDisconnected(remoteAddress: String, error: String?) {}
        fun onServerError(message: String) {}
    }

    private val nextSessionId = AtomicInteger(0)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null

    /** Guards which session is active and which are waiting; never held while calling out. */
    private val sessionLock = Any()
    @Volatile private var activeSessionId = NO_SESSION
    private var activeSocket: Socket? = null
    private val waitingSockets = LinkedHashMap<Int, Socket>()

    /** Keeps "is this session active" and the call it allows together; stop() must never take it. */
    private val forwardLock = Any()

    @Synchronized
    override fun start() {
        if (running) return
        running = true
        val socket = try {
            openServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
        } catch (e: IOException) {
            running = false
            callbacks.onServerError("ポート $port で待ち受けできません: ${e.message}")
            return
        }
        serverSocket = socket
        callbacks.onListening(port)
        acceptThread = Thread({ acceptLoop(socket) }, "RtmpIngestAccept").also { it.start() }
    }

    @Synchronized
    override fun stop() {
        if (!running) return
        running = false
        val listening = serverSocket
        synchronized(sessionLock) {
            serverSocket = null
            activeSessionId = NO_SESSION
            closeQuietly(activeSocket)
            activeSocket = null
            waitingSockets.values.forEach(::closeQuietly)
            waitingSockets.clear()
        }
        closeQuietly(listening)
        acceptThread?.join(1000)
        acceptThread = null
    }

    private fun acceptLoop(server: ServerSocket) {
        while (running) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (running) {
                    log("accept failed: ${e.message}")
                    callbacks.onServerError("RTMPの待ち受けが停止しました: ${e.message}")
                }
                return
            }
            val sessionId = synchronized(sessionLock) {
                // stop() can run while accept() is returning a connection; nobody would close that session.
                if (serverSocket !== server) {
                    closeQuietly(socket)
                    return
                }
                // Dropping the oldest, not the newcomer, keeps a reconnecting source from queueing behind idle sockets.
                if (waitingSockets.size >= MAX_WAITING_SESSIONS) {
                    closeQuietly(waitingSockets.remove(waitingSockets.keys.first()))
                }
                nextSessionId.incrementAndGet().also { waitingSockets[it] = socket }
            }
            Thread({ runSession(socket, sessionId) }, "RtmpIngestSession-$sessionId").start()
        }
    }

    private fun runSession(socket: Socket, sessionId: Int) {
        val remote = socket.inetAddress?.hostAddress ?: "unknown"
        log("client connected: $remote")
        var error: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = prePublishTimeoutMs
            socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
            RtmpServerSession(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                listener = SessionScopedListener(sessionId, socket, remote),
                log = log,
            ).run()
        } catch (e: Throwable) {
            // Errors too: left uncaught on this thread they would end the whole app, not just this connection.
            error = e.message ?: e.javaClass.simpleName
            log("session $sessionId error: $error")
        } finally {
            closeQuietly(socket)
            synchronized(forwardLock) {
                if (release(sessionId)) callbacks.onClientDisconnected(remote, error)
            }
        }
    }

    /** Makes a waiting session the active one and closes the session it replaces. */
    private fun promote(sessionId: Int, socket: Socket): Boolean = synchronized(sessionLock) {
        // A session closed by stop() or dropped from the queue can still find a publish in its read buffer.
        if (waitingSockets.remove(sessionId) == null) return false
        activeSessionId = sessionId
        closeQuietly(activeSocket)
        activeSocket = socket
        true
    }

    /** Forgets an ended session and tells whether it was the active one. */
    private fun release(sessionId: Int): Boolean = synchronized(sessionLock) {
        waitingSockets.remove(sessionId)
        if (activeSessionId != sessionId) return false
        activeSessionId = NO_SESSION
        activeSocket = null
        true
    }

    private inner class SessionScopedListener(
        private val sessionId: Int,
        private val socket: Socket,
        private val remote: String,
    ) : RtmpPublishListener {
        private inline fun ifActive(forward: () -> Unit) {
            synchronized(forwardLock) {
                if (activeSessionId == sessionId) forward()
            }
        }

        override fun onPublishStart(app: String, streamName: String) {
            synchronized(forwardLock) {
                if (activeSessionId != sessionId) {
                    if (!promote(sessionId, socket)) return
                    socket.soTimeout = READ_TIMEOUT_MS
                    callbacks.onClientConnected(remote)
                }
                publishListener.onPublishStart(app, streamName)
            }
        }

        override fun onMetadata(metadata: StreamMetadata) = ifActive { publishListener.onMetadata(metadata) }

        override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) =
            ifActive { publishListener.onVideo(packet, timestampMs) }

        override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) =
            ifActive { publishListener.onAudio(packet, timestampMs) }

        override fun onPublishStop() = ifActive { publishListener.onPublishStop() }
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val NO_SESSION = 0
        private const val MAX_WAITING_SESSIONS = 4
        private const val PRE_PUBLISH_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val RECEIVE_BUFFER_BYTES = 1024 * 1024
    }
}
