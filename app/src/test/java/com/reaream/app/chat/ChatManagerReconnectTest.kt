package com.reaream.app.chat

import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

class ChatManagerReconnectTest {

    private class FakeSocket(private val request: Request, val listener: WebSocketListener) : WebSocket {
        @Volatile var closed = false

        override fun request(): Request = request
        override fun queueSize(): Long = 0
        override fun send(text: String): Boolean = true
        override fun send(bytes: ByteString): Boolean = true
        override fun cancel() = Unit

        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }

        fun fail() = listener.onFailure(this, IOException("network lost"), null)
    }

    private val sockets = CopyOnWriteArrayList<FakeSocket>()
    private val manager = ChatManager(
        reconnectDelayMs = 30,
        socketFactory = { request, listener -> FakeSocket(request, listener).also { sockets += it } },
        logError = { _, _ -> },
    )

    private fun waitPastReconnectDelay() = Thread.sleep(300)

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
}
