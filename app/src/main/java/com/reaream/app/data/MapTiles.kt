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
