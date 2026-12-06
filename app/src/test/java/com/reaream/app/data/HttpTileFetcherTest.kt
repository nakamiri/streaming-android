package com.reaream.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

class HttpTileFetcherTest {

    private class TrackedStream(delegate: InputStream) : FilterInputStream(delegate) {
        var closed = false
        override fun close() {
            closed = true
            super.close()
        }
    }

    private class FakeConnection(
        url: URL,
        private val code: Int = 200,
        val body: TrackedStream = TrackedStream(ByteArrayInputStream(byteArrayOf(1, 2, 3))),
    ) : HttpURLConnection(url) {
        var disconnected = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() {
            disconnected = true
        }
        override fun getResponseCode() = code
        override fun getInputStream(): InputStream = body
    }

    private val key = TileKey(zoom = 15, x = 29105, y = 12903)

    @Test
    fun `fetch requests the tile URL with the app User-Agent and returns the body`() {
        lateinit var connection: FakeConnection
        val fetcher = HttpTileFetcher { url -> FakeConnection(url).also { connection = it } }

        val bytes = fetcher.fetch(key)

        assertArrayEquals(byteArrayOf(1, 2, 3), bytes)
        assertEquals("https://tile.openstreetmap.org/15/29105/12903.png", connection.url.toString())
        assertEquals("Reaream/0.1 (Android streaming app)", connection.getRequestProperty("User-Agent"))
    }

    @Test
    fun `fetch closes the response stream and keeps the connection reusable`() {
        lateinit var connection: FakeConnection
        val fetcher = HttpTileFetcher { url -> FakeConnection(url).also { connection = it } }

        fetcher.fetch(key)

        assertTrue(connection.body.closed)
        assertFalse(connection.disconnected)
    }

    @Test
    fun `fetch rejects a non-200 response and disconnects`() {
        lateinit var connection: FakeConnection
        val fetcher = HttpTileFetcher { url -> FakeConnection(url, code = 404).also { connection = it } }

        assertThrows(IOException::class.java) { fetcher.fetch(key) }

        assertTrue(connection.disconnected)
    }

    @Test
    fun `fetch closes the stream and disconnects when reading fails`() {
        val failing = TrackedStream(object : InputStream() {
            override fun read(): Int = throw IOException("reset")
        })
        lateinit var connection: FakeConnection
        val fetcher = HttpTileFetcher { url -> FakeConnection(url, body = failing).also { connection = it } }

        assertThrows(IOException::class.java) { fetcher.fetch(key) }

        assertTrue(failing.closed)
        assertTrue(connection.disconnected)
    }
}
