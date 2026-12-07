package com.reaream.app.data

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

internal data class TileKey(val zoom: Int, val x: Int, val y: Int)

/** Downloads one OpenStreetMap raster tile as encoded PNG bytes. */
internal class HttpTileFetcher(
    private val open: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) {
    fun fetch(key: TileKey): ByteArray {
        val connection = open(URL("https://tile.openstreetmap.org/${key.zoom}/${key.x}/${key.y}.png"))
        try {
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("Tile $key returned HTTP $code")
            // Closing a fully read stream hands the connection back for the next tile.
            return connection.inputStream.use { it.readBytes() }
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }

    private companion object {
        const val USER_AGENT = "Reaream/0.1 (Android streaming app)"
        const val TIMEOUT_MS = 5000
    }
}

/** Keeps downloaded tiles in memory so an unchanged area is not downloaded again. */
internal class TileCache(
    private val maxTiles: Int = DEFAULT_MAX_TILES,
    private val fetch: (TileKey) -> ByteArray,
) {
    private val tiles = object : LinkedHashMap<TileKey, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TileKey, ByteArray>) = size > maxTiles
    }

    fun get(key: TileKey): ByteArray {
        synchronized(tiles) { tiles[key] }?.let { return it }
        val bytes = fetch(key)
        synchronized(tiles) { tiles[key] = bytes }
        return bytes
    }

    /** Drops a tile whose bytes turned out to be unusable. */
    fun remove(key: TileKey) {
        synchronized(tiles) { tiles.remove(key) }
    }

    companion object {
        const val DEFAULT_MAX_TILES = 64
    }
}

/** Tile column for [x] on a map that repeats east-west, so the grid around ±180° stays valid. */
internal fun wrapTileX(x: Int, zoom: Int): Int = Math.floorMod(x, 1 shl zoom)

/** False above and below the Web Mercator limit (about ±85°), where the server has no tile. */
internal fun isTileYInRange(y: Int, zoom: Int): Boolean = y in 0 until (1 shl zoom)
