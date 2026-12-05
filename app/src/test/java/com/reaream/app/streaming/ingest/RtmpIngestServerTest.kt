package com.reaream.app.streaming.ingest

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** Runs the server on a real loopback socket, the way the camera talks to it over Wi-Fi. */
class RtmpIngestServerTest {

    private class RecordingCallbacks : RtmpIngestServer.Callbacks {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val disconnectErrors: MutableList<String?> = Collections.synchronizedList(mutableListOf())

        override fun onListening(port: Int) {
            events += "listening"
        }

        override fun onClientConnected(remoteAddress: String) {
            events += "connected"
        }

        override fun onClientDisconnected(remoteAddress: String, error: String?) {
            disconnectErrors += error
            events += "disconnected"
        }

        override fun onServerError(message: String) {
            events += "error:$message"
        }
    }

    private lateinit var listener: RecordingPublishListener
    private lateinit var callbacks: RecordingCallbacks
    private var port = 0
    private var server: RtmpIngestServer? = null
    private val clients = mutableListOf<Socket>()

    @Before
    fun setUp() {
        listener = RecordingPublishListener()
        callbacks = RecordingCallbacks()
        port = ServerSocket(0).use { it.localPort }
    }

    @After
    fun tearDown() {
        clients.forEach { runCatching { it.close() } }
        server?.stop()
    }

    private fun startServer(publishListener: RtmpPublishListener = listener): RtmpIngestServer =
        RtmpIngestServer(port, publishListener, callbacks).also {
            server = it
            it.start()
        }

    private fun connect(): Socket = Socket().also {
        it.connect(InetSocketAddress("127.0.0.1", port), 2000)
        it.soTimeout = 2000
        clients += it
    }

    private fun Socket.send(bytes: ByteArray) {
        getOutputStream().apply {
            write(bytes)
            flush()
        }
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $description")
            Thread.sleep(10)
        }
    }

    private fun events() = synchronized(listener.events) { listener.events.toList() }

    @Test
    fun `publisher connects and its video is delivered`() {
        startServer()
        val camera = connect()

        camera.send(
            RtmpPublisherScript().connectAndPublish().apply {
                media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())
                media(RtmpMessageType.VIDEO, 33, avcKeyFrame())
            }.bytes(),
        )

        waitUntil("two video packets") { listener.videoPackets.size == 2 }
        assertEquals(listOf("start:live/stream"), events())
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())

        camera.close()
        waitUntil("publish stop") { events().contains("stop") }
        waitUntil("disconnect") { callbacks.events.contains("disconnected") }
    }

    @Test
    fun `reconnecting camera replaces a connection that was left half open`() {
        startServer()
        val stale = connect()
        stale.send(RtmpPublisherScript().connectAndPublish().bytes())
        waitUntil("first publish") { events() == listOf("start:live/stream") }

        // Wi-Fi dropped: the camera reconnects while the old socket is still open on our side.
        val fresh = connect()
        fresh.send(
            RtmpPublisherScript().connectAndPublish().apply {
                media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())
            }.bytes(),
        )

        waitUntil("second publish") { events().count { it.startsWith("start:") } == 2 }
        waitUntil("video from the new connection") { listener.videoPackets.size == 1 }
        // The replaced session ends quietly: no stop or disconnect that would tear down the new one.
        Thread.sleep(200)
        assertEquals(listOf("start:live/stream", "start:live/stream"), events())
        assertEquals(listOf("listening", "connected", "connected"), callbacks.events.toList())

        // The server closed the stale socket: reading ends (EOF or reset) instead of timing out.
        val staleRead = runCatching { stale.getInputStream().readAllBytes() }
        assertFalse(
            "stale connection is still open",
            staleRead.exceptionOrNull() is java.net.SocketTimeoutException,
        )

        fresh.close()
        waitUntil("stop from the new connection") { events().last() == "stop" }
        waitUntil("disconnect") { callbacks.events.last() == "disconnected" }
    }

    @Test
    fun `stop closes the publisher and reports nothing afterwards`() {
        val server = startServer()
        val camera = connect()
        camera.send(RtmpPublisherScript().connectAndPublish().bytes())
        waitUntil("publish") { events() == listOf("start:live/stream") }

        server.stop()

        Thread.sleep(200)
        assertEquals(listOf("start:live/stream"), events())
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())
        assertThrows(ConnectException::class.java) {
            Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 1000) }
        }
    }

    @Test
    fun `port in use is reported as a server error`() {
        ServerSocket().use { blocker ->
            blocker.bind(InetSocketAddress(port))

            startServer()

            val error = callbacks.events.single()
            assertTrue(error, error.startsWith("error:") && error.contains("$port"))
        }
    }

    @Test
    fun `server can listen again on the same port after stop`() {
        startServer().stop()

        startServer()
        val camera = connect()
        camera.send(RtmpPublisherScript().connectAndPublish().bytes())

        waitUntil("publish after restart") { events() == listOf("start:live/stream") }
    }

    @Test
    fun `garbage from a stranger on the port ends only that connection`() {
        startServer()
        val stranger = connect()
        stranger.send("GET / HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray())
        waitUntil("stranger disconnected") { callbacks.events.contains("disconnected") }

        val camera = connect()
        camera.send(RtmpPublisherScript().connectAndPublish().bytes())

        waitUntil("camera publish") { events() == listOf("start:live/stream") }
    }

    @Test
    fun `error thrown while handling a publisher ends that connection instead of the app`() {
        val escaped = Collections.synchronizedList(mutableListOf<Throwable>())
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, error -> escaped += error }
        try {
            startServer(
                object : RtmpPublishListener {
                    override fun onPublishStart(app: String, streamName: String) {
                        throw OutOfMemoryError("simulated")
                    }
                },
            )
            val camera = connect()
            camera.send(RtmpPublisherScript().connectAndPublish().bytes())

            waitUntil("disconnect") { callbacks.events.contains("disconnected") }
            assertEquals(listOf<String?>("simulated"), callbacks.disconnectErrors.toList())
            Thread.sleep(100)
            assertEquals(emptyList<Throwable>(), escaped.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        }
    }

    @Test
    fun `publisher accepted while the server is stopping is closed`() {
        val camera = Socket().also { clients += it }
        val accepted = ServerSocket(0).use { helper ->
            camera.connect(InetSocketAddress("127.0.0.1", helper.localPort), 2000)
            helper.accept()
        }
        camera.soTimeout = 2000
        val accepting = CountDownLatch(1)
        val closing = CountDownLatch(1)
        // accept() had already taken the connection when stop() closed the server socket.
        val racing = object : ServerSocket() {
            private var handedOut = false

            override fun accept(): Socket {
                accepting.countDown()
                closing.await()
                if (handedOut) throw SocketException("Socket closed")
                handedOut = true
                return accepted
            }

            override fun close() {
                super.close()
                closing.countDown()
            }
        }
        val server = RtmpIngestServer(port, listener, callbacks, {}) { racing }.also {
            server = it
            it.start()
        }
        accepting.await()

        server.stop()

        val read = runCatching { camera.getInputStream().read() }
        assertFalse("connection is still open", read.exceptionOrNull() is SocketTimeoutException)
        assertEquals(listOf("listening"), callbacks.events.toList())
    }
}
