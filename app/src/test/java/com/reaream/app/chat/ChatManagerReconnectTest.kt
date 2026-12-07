package com.reaream.app.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class ChatManagerReconnectTest {

    private class FakeSocket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        @Volatile var closed = false

        override fun request(): Request = request
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        override fun cancel() = Unit

        // OkHttp reports onClosed only after both sides have sent a close frame.
        @Volatile private var peerClosed = false

        override fun close(code: Int, reason: String?): Boolean {
            // OkHttp refuses codes that may not be sent, such as the 1005 it reports for a close without one.
            require(code !in 1004..1006) { "Code $code is reserved and may not be used." }
            if (closed) return false
            closed = true
            if (peerClosed) listener.onClosed(this, code, reason.orEmpty())
            return true
        }

        fun fail() = listener.onFailure(this, IOException("network lost"), null)

        fun closeFromServer() {
            peerClosed = true
            listener.onClosing(this, 1005, "")
        }

        fun acknowledgeClose() = listener.onClosed(this, 1000, "Disconnecting")
    }

    private val sockets = CopyOnWriteArrayList<FakeSocket>()
    private val dispatcher = StandardTestDispatcher()
    private val manager = ChatManager(
        reconnectDelayMs = 30,
        socketFactory = { request, listener -> FakeSocket(request, listener).also { sockets += it } },
        logError = { _, _ -> },
        dispatcher = dispatcher,
    )

    @After
    fun tearDown() = manager.release()

    /** Runs every pending retry; virtual time passes the reconnect delay at once. */
    private fun waitPastReconnectDelay() = dispatcher.scheduler.advanceUntilIdle()

    @Test
    fun `failed connection is retried`() {
        manager.connectTwitch("channel")
        sockets[0].fail()
        waitPastReconnectDelay()

        assertEquals(2, sockets.size)
    }

    @Test
    fun `disconnect cancels the pending retry`() {
        manager.connectTwitch("channel")
        sockets[0].fail()
        manager.disconnect()
        waitPastReconnectDelay()

        assertEquals(1, sockets.size)
    }

    @Test
    fun `failure reported after disconnect does not reconnect`() {
        manager.connectTwitch("channel")
        manager.disconnect()
        sockets[0].fail()
        waitPastReconnectDelay()

        assertEquals(1, sockets.size)
        assertTrue(sockets[0].closed)
    }

    @Test
    fun `connecting again closes the previous socket and leaves one connection`() {
        manager.connectTwitch("channel")
        sockets[0].fail()
        manager.connectTwitch("channel")
        waitPastReconnectDelay()

        assertEquals(2, sockets.size)
        assertTrue(sockets[0].closed)
        assertFalse(sockets[1].closed)
    }

    @Test
    fun `connection closed by the server is retried`() {
        manager.connectTwitch("channel")
        sockets[0].closeFromServer()
        waitPastReconnectDelay()

        assertTrue(sockets[0].closed)
        assertEquals(2, sockets.size)
        assertFalse(manager.isConnected.value)
    }

    @Test
    fun `disconnect cancels the retry of a connection closed by the server`() {
        manager.connectTwitch("channel")
        sockets[0].closeFromServer()
        manager.disconnect()
        waitPastReconnectDelay()

        assertEquals(1, sockets.size)
    }

    @Test
    fun `close completed after disconnect does not reconnect`() {
        manager.connectTwitch("channel")
        manager.disconnect()
        sockets[0].acknowledgeClose()
        waitPastReconnectDelay()

        assertEquals(1, sockets.size)
    }

    @Test
    fun `close of a replaced connection does not reconnect`() {
        manager.connectTwitch("channel")
        manager.connectTwitch("other")
        sockets[0].acknowledgeClose()
        waitPastReconnectDelay()

        assertEquals(2, sockets.size)
        assertFalse(sockets[1].closed)
    }
}
