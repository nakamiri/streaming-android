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
 * Listens for RTMP publishers on [port] and runs one [RtmpServerSession] at a time.
 *
 * A new connection replaces the current one, so a source that reconnects after a
 * Wi-Fi drop is accepted immediately instead of waiting for the old socket to time out.
 * Events from replaced sessions are not forwarded.
 */
class RtmpIngestServer(
    private val port: Int,
    private val publishListener: RtmpPublishListener,
    private val callbacks: Callbacks,
    private val log: (String) -> Unit = {},
) : RtmpIngestServerHandle {
    interface Callbacks {
        fun onListening(port: Int) {}
        fun onClientConnected(remoteAddress: String) {}
        fun onClientDisconnected(remoteAddress: String, error: String?) {}
        fun onServerError(message: String) {}
    }

    private val activeSessionId = AtomicInteger(0)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    @Volatile private var running = false
    private var acceptThread: Thread? = null

    @Synchronized
    override fun start() {
        if (running) return
        running = true
        val socket = try {
            ServerSocket().apply {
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
        activeSessionId.incrementAndGet()
        closeQuietly(serverSocket)
        closeQuietly(clientSocket)
        serverSocket = null
        clientSocket = null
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
            val sessionId = activeSessionId.incrementAndGet()
            closeQuietly(clientSocket)
            clientSocket = socket
            Thread({ runSession(socket, sessionId) }, "RtmpIngestSession-$sessionId").start()
        }
    }

    private fun runSession(socket: Socket, sessionId: Int) {
        val remote = socket.inetAddress?.hostAddress ?: "unknown"
        log("client connected: $remote")
        callbacks.onClientConnected(remote)
        var error: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = READ_TIMEOUT_MS
            socket.receiveBufferSize = RECEIVE_BUFFER_BYTES
            RtmpServerSession(
                input = socket.getInputStream(),
                output = socket.getOutputStream(),
                listener = SessionScopedListener(sessionId),
                log = log,
            ).run()
        } catch (e: Throwable) {
            // Errors too: left uncaught on this thread they would end the whole app, not just this connection.
            if (activeSessionId.get() == sessionId) {
                error = e.message ?: e.javaClass.simpleName
                log("session error: $error")
            }
        } finally {
            closeQuietly(socket)
            if (activeSessionId.get() == sessionId) {
                callbacks.onClientDisconnected(remote, error)
            }
        }
    }

    private inner class SessionScopedListener(private val sessionId: Int) : RtmpPublishListener {
        private fun active() = activeSessionId.get() == sessionId

        override fun onPublishStart(app: String, streamName: String) {
            if (active()) publishListener.onPublishStart(app, streamName)
        }

        override fun onMetadata(metadata: StreamMetadata) {
            if (active()) publishListener.onMetadata(metadata)
        }

        override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {
            if (active()) publishListener.onVideo(packet, timestampMs)
        }

        override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {
            if (active()) publishListener.onAudio(packet, timestampMs)
        }

        override fun onPublishStop() {
            if (active()) publishListener.onPublishStop()
        }
    }

    private fun closeQuietly(closeable: java.io.Closeable?) {
        try {
            closeable?.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val READ_TIMEOUT_MS = 10_000
        private const val RECEIVE_BUFFER_BYTES = 1024 * 1024
    }
}
