package com.reaream.app.streaming.ingest

import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch

/** Runs the server on a real loopback socket, the way the camera talks to it over Wi-Fi. */
class RtmpIngestServerTest {

    private class RecordingCallbacks : RtmpIngestServer.Callbacks {
        val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
        val disconnectErrors: MutableList<String?> = Collections.synchronizedList(mutableListOf())

        @Volatile var listeningPort = 0

        override fun onListening(port: Int) {
            listeningPort = port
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
    /** 0 lets the system pick a free port; the server reports the one it bound. */
    private var port = 0
    private var server: RtmpIngestServer? = null
    private val clients = mutableListOf<Socket>()

    @Before
    fun setUp() {
        listener = RecordingPublishListener()
        callbacks = RecordingCallbacks()
    }

    @After
    fun tearDown() {
        clients.forEach { runCatching { it.close() } }
        server?.stop()
    }

    private fun startServer(
        publishListener: RtmpPublishListener = listener,
        prePublishTimeoutMs: Int = 10_000,
    ): RtmpIngestServer =
        RtmpIngestServer(port, publishListener, callbacks, {}, prePublishTimeoutMs) { LoopbackServerSocket() }.also {
            server = it
            it.start()
            if (callbacks.listeningPort != 0) port = callbacks.listeningPort
        }

    private fun connect(): Socket = Socket().also {
        it.connect(InetSocketAddress("127.0.0.1", port), 10_000)
        it.soTimeout = 10_000
        clients += it
    }

    private fun Socket.send(bytes: ByteArray) {
        getOutputStream().apply {
            write(bytes)
            flush()
        }
    }

    private fun waitUntil(description: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for $description")
            Thread.sleep(10)
        }
    }

    private fun events() = synchronized(listener.events) { listener.events.toList() }

    /** Completes the RTMP handshake; the reply proves the server accepted this and every earlier connection. */
    private fun handshake(): Socket = connect().also {
        it.send(RtmpPublisherScript().bytes())
        it.getInputStream().readNBytes(1 + 2 * RtmpServerHandshake.PACKET_SIZE)
    }

    private fun publish(): Socket = connect().also {
        it.send(RtmpPublisherScript().connectAndPublish().bytes())
    }

    private fun Socket.sendVideo(timestamp: Int) {
        val script = RtmpPublisherScript(includeHandshake = false)
        script.media(RtmpMessageType.VIDEO, timestamp, avcKeyFrame())
        send(script.bytes())
    }

    private fun assertStillOpen(socket: Socket) {
        socket.soTimeout = 200
        val read = runCatching { socket.getInputStream().read() }
        assertTrue("connection was closed: $read", read.exceptionOrNull() is SocketTimeoutException)
    }

    private fun assertClosedByServer(socket: Socket) {
        val read = runCatching { socket.getInputStream().readAllBytes() }
        assertFalse("connection is still open", read.exceptionOrNull() is SocketTimeoutException)
    }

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
            blocker.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0))
            port = blocker.localPort

            startServer()

            val error = callbacks.events.single()
            assertTrue(error, error.startsWith("error:") && error.contains("$port"))
        }
    }

    @Test
    fun `socket that fails to bind is closed`() {
        val failing = object : ServerSocket() {
            override fun bind(endpoint: java.net.SocketAddress?) = throw java.net.BindException("in use")
        }
        server = RtmpIngestServer(port, listener, callbacks, {}, 10_000) { failing }.also { it.start() }

        assertTrue(failing.isClosed)
        assertTrue(callbacks.events.single().startsWith("error:"))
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
        assertClosedByServer(stranger)
        assertEquals(listOf("listening"), callbacks.events.toList())

        val camera = connect()
        camera.send(RtmpPublisherScript().connectAndPublish().bytes())

        waitUntil("camera publish") { events() == listOf("start:live/stream") }
    }

    @Test
    fun `error thrown while handling a publisher ends that connection instead of the app`() {
        val escaped = Collections.synchronizedList(mutableListOf<Throwable>())
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        // Threads left running by other tests may die meanwhile: only this server's threads count.
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            if (thread.name.startsWith("RtmpIngest")) escaped += error else previousHandler?.uncaughtException(thread, error)
        }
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
    fun `connection that sends nothing does not interrupt the live publisher`() {
        startServer()
        val camera = publish()
        waitUntil("publish") { events() == listOf("start:live/stream") }

        connect()
        handshake()
        camera.sendVideo(0)

        waitUntil("video from the live publisher") { listener.videoPackets.size == 1 }
        assertEquals(listOf("start:live/stream"), events())
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())
    }

    @Test
    fun `newcomer replaces the live publisher only when it reaches publish`() {
        startServer()
        val camera = publish()
        waitUntil("first publish") { events() == listOf("start:live/stream") }

        val newcomer = handshake()
        newcomer.send(
            RtmpPublisherScript(includeHandshake = false).apply {
                command(3, 0, "connect", 1.0, mapOf("app" to "live"))
            }.bytes(),
        )
        // The connect reply shows the server handled the newcomer's command before the camera sends more.
        newcomer.getInputStream().read()
        camera.sendVideo(0)
        waitUntil("video from the live publisher") { listener.videoPackets.size == 1 }
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())

        newcomer.send(
            RtmpPublisherScript(includeHandshake = false).apply {
                command(3, 0, "createStream", 2.0, null)
                command(8, 1, "publish", 3.0, null, "stream", "live")
                media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())
            }.bytes(),
        )

        waitUntil("video from the newcomer") { listener.videoPackets.size == 2 }
        assertClosedByServer(camera)
        Thread.sleep(200)
        assertEquals(listOf("start:live/stream", "start:live/stream"), events())
        assertEquals(listOf("listening", "connected", "connected"), callbacks.events.toList())
    }

    @Test
    fun `connection that closes before publishing reports no disconnect`() {
        startServer()
        val camera = publish()
        waitUntil("publish") { events() == listOf("start:live/stream") }

        handshake().close()
        val stranger = connect()
        stranger.send("GET / HTTP/1.1\r\nHost: phone\r\n\r\n".toByteArray())
        assertClosedByServer(stranger)

        Thread.sleep(200)
        camera.sendVideo(0)
        waitUntil("video from the live publisher") { listener.videoPackets.size == 1 }
        assertEquals(listOf("start:live/stream"), events())
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())
    }

    @Test
    fun `oldest waiting connection is closed when a fifth one arrives`() {
        startServer()
        val camera = publish()
        waitUntil("publish") { events() == listOf("start:live/stream") }

        val waiting = List(4) { handshake() }
        val fifth = handshake()

        assertClosedByServer(waiting[0])
        (waiting.drop(1) + fifth).forEach { assertStillOpen(it) }
        camera.sendVideo(0)
        waitUntil("video from the live publisher") { listener.videoPackets.size == 1 }
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())
    }

    @Test
    fun `connection that stays silent before publish is closed`() {
        startServer(prePublishTimeoutMs = 300)

        val idle = handshake()

        assertClosedByServer(idle)
        assertEquals(listOf("listening"), callbacks.events.toList())
    }

    @Test
    fun `publisher is not held to the timeout of waiting connections`() {
        startServer(prePublishTimeoutMs = 300)
        val camera = publish()
        waitUntil("publish") { events() == listOf("start:live/stream") }

        Thread.sleep(700)
        camera.sendVideo(0)

        waitUntil("video after a pause") { listener.videoPackets.size == 1 }
        assertEquals(listOf("listening", "connected"), callbacks.events.toList())
    }

    @Test
    fun `stop closes connections that have not published`() {
        val server = startServer()
        val waiting = List(2) { handshake() }

        server.stop()

        waiting.forEach { assertClosedByServer(it) }
        assertEquals(listOf("listening"), callbacks.events.toList())
    }

    @Test
    fun `publisher accepted while the server is stopping is closed`() {
        val camera = Socket().also { clients += it }
        val accepted = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { helper ->
            camera.connect(InetSocketAddress("127.0.0.1", helper.localPort), 10_000)
            helper.accept()
        }
        camera.soTimeout = 10_000
        val accepting = CountDownLatch(1)
        val closing = CountDownLatch(1)
        // accept() had already taken the connection when stop() closed the server socket.
        val racing = object : LoopbackServerSocket() {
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
        val server = RtmpIngestServer(port, listener, callbacks, {}, 10_000) { racing }.also {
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

/**
 * Binds to loopback instead of every address. On macOS a wildcard bind with SO_REUSEADDR succeeds on a port that
 * another process (such as the Gradle daemon) listens on at 127.0.0.1, and the test's connections then reach it.
 */
private open class LoopbackServerSocket : ServerSocket() {
    override fun bind(endpoint: SocketAddress?, backlog: Int) {
        val port = (endpoint as? InetSocketAddress)?.port ?: 0
        super.bind(InetSocketAddress(InetAddress.getLoopbackAddress(), port), backlog)
    }
}
