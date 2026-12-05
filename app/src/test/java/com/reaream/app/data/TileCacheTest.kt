package com.reaream.app.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class TileCacheTest {

    private val fetched = mutableListOf<TileKey>()
    private var failing = false

    private fun cache(maxTiles: Int = 4) = TileCache(maxTiles) { key ->
        fetched += key
        if (failing) throw IOException("offline")
        byteArrayOf(key.x.toByte(), key.y.toByte())
    }

    private fun tile(x: Int, zoom: Int = 15) = TileKey(zoom, x, 0)

    @Test
    fun `same tile is downloaded once`() {
        val cache = cache()

        val first = cache.get(tile(1))
        val second = cache.get(tile(1))

        assertEquals(listOf(tile(1)), fetched)
        assertArrayEquals(first, second)
    }

    @Test
    fun `tiles are kept apart by zoom, x and y`() {
        val cache = cache()

        cache.get(TileKey(15, 1, 2))
        cache.get(TileKey(16, 1, 2))
        cache.get(TileKey(15, 2, 2))
        cache.get(TileKey(15, 1, 3))

        assertEquals(4, fetched.size)
    }

    @Test
    fun `failed download is not cached`() {
        val cache = cache()
        failing = true
        assertThrows(IOException::class.java) { cache.get(tile(1)) }

        failing = false
        val bytes = cache.get(tile(1))

        assertEquals(listOf(tile(1), tile(1)), fetched)
        assertArrayEquals(byteArrayOf(1, 0), bytes)
    }

    @Test
    fun `least recently used tile is dropped when the cache is full`() {
        val cache = cache(maxTiles = 2)
        cache.get(tile(1))
        cache.get(tile(2))
        cache.get(tile(1))
        cache.get(tile(3))
        fetched.clear()

        cache.get(tile(1))
        cache.get(tile(3))
        cache.get(tile(2))

        assertEquals(listOf(tile(2)), fetched)
    }

    @Test
    fun `removed tile is downloaded again`() {
        val cache = cache()
        cache.get(tile(1))

        cache.remove(tile(1))
        cache.get(tile(1))

        assertEquals(listOf(tile(1), tile(1)), fetched)
    }
}
