package com.reaream.app.data

import android.graphics.*
import android.location.Location
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.*

/**
 * Fetches OpenStreetMap raster tiles for the current location.
 * Re-fetches only when the location changes significantly or tiles were missing.
 */
class MapTileProvider {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val tiles = TileCache(fetch = HttpTileFetcher()::fetch)

    private val _mapBitmap = MutableStateFlow<Bitmap?>(null)
    val mapBitmap: StateFlow<Bitmap?> = _mapBitmap.asStateFlow()

    private val gate = MapRequestGate()

    fun updateLocation(location: Location, zoom: Int, showMarker: Boolean = true) {
        gate.offer(MapRequest(location.latitude, location.longitude, zoom, showMarker))?.let(::fetch)
    }

    private fun fetch(first: MapRequest) {
        scope.launch {
            var request: MapRequest? = first
            while (request != null) {
                val map = try {
                    fetchTileWithMarker(request.latitude, request.longitude, request.zoom, request.showMarker)
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to fetch map tile", e)
                    null
                } catch (e: Error) {
                    // The gate must still hear that this fetch ended, or no later map is fetched.
                    Log.e(TAG, "Map composition failed", e)
                    null
                }
                if (map != null) _mapBitmap.value = map.bitmap
                request = when (val next = gate.finished(complete = map?.complete == true)) {
                    is MapNext.Fetch -> next.request
                    is MapNext.RetryAfter -> {
                        retryLater(next)
                        null
                    }
                    null -> null
                }
            }
        }
    }

    private fun retryLater(retry: MapNext.RetryAfter) {
        scope.launch {
            delay(retry.delayMs)
            gate.retryDue(retry.ticket)?.let(::fetch)
        }
    }

    private class ComposedMap(val bitmap: Bitmap, val complete: Boolean)

    private fun fetchTileWithMarker(lat: Double, lng: Double, zoom: Int, showMarker: Boolean = true): ComposedMap {
        // Calculate tile coordinates
        val tileX = lngToTileX(lng, zoom)
        val tileY = latToTileY(lat, zoom)

        // Fetch 3x3 grid of tiles for better coverage
        val combinedSize = 256 * 3
        val combined = Bitmap.createBitmap(combinedSize, combinedSize, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(combined)
        var complete = true

        val missingPaint = Paint().apply { color = Color.LTGRAY }
        for (dy in -1..1) {
            for (dx in -1..1) {
                val tx = wrapTileX(tileX + dx, zoom)
                val ty = tileY + dy
                val left = ((dx + 1) * 256).toFloat()
                val top = ((dy + 1) * 256).toFloat()
                // Past the pole there is no tile to download: the gray square is the final picture.
                if (!isTileYInRange(ty, zoom)) {
                    canvas.drawRect(left, top, left + 256, top + 256, missingPaint)
                    continue
                }
                try {
                    val tile = fetchTile(tx, ty, zoom)
                    canvas.drawBitmap(tile, left, top, null)
                    if (tile != combined) tile.recycle()
                } catch (e: Exception) {
                    complete = false
                    canvas.drawRect(left, top, left + 256, top + 256, missingPaint)
                }
            }
        }

        // Calculate pixel position of the marker within the 3x3 grid
        val fracX = lngToTileXFrac(lng, zoom) - tileX
        val fracY = latToTileYFrac(lat, zoom) - tileY
        val markerX = ((fracX + 1) * 256).toFloat() // +1 for the offset of center tile
        val markerY = ((fracY + 1) * 256).toFloat()

        // Draw marker if enabled
        if (showMarker) drawMarker(canvas, markerX, markerY)

        // Crop to center portion (the visible map area)
        val cropSize = 256 * 2
        val cropX = (combinedSize - cropSize) / 2
        val cropY = (combinedSize - cropSize) / 2
        val cropped = Bitmap.createBitmap(combined, cropX, cropY, cropSize, cropSize)
        if (cropped != combined) combined.recycle()

        return ComposedMap(cropped, complete)
    }

    private fun fetchTile(x: Int, y: Int, zoom: Int): Bitmap {
        val key = TileKey(zoom, x, y)
        val bytes = tiles.get(key)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap == null) {
            tiles.remove(key)
            throw Exception("Failed to decode tile")
        }
        return bitmap
    }

    private fun drawMarker(canvas: Canvas, x: Float, y: Float) {
        // Blue circle with white border
        val outerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(33, 150, 243) // Material Blue
            style = Paint.Style.FILL
        }
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(80, 0, 0, 0)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(x, y + 2f, 14f, shadowPaint)
        canvas.drawCircle(x, y, 12f, outerPaint)
        canvas.drawCircle(x, y, 8f, innerPaint)
    }

    fun release() {
        scope.cancel()
        _mapBitmap.value?.recycle()
        _mapBitmap.value = null
    }

    companion object {
        private const val TAG = "MapTileProvider"

        fun lngToTileX(lng: Double, zoom: Int): Int {
            return ((lng + 180.0) / 360.0 * (1 shl zoom)).toInt()
        }

        fun latToTileY(lat: Double, zoom: Int): Int {
            val latRad = Math.toRadians(lat)
            return ((1 - ln(tan(latRad) + 1 / cos(latRad)) / PI) / 2 * (1 shl zoom)).toInt()
        }

        fun lngToTileXFrac(lng: Double, zoom: Int): Double {
            return (lng + 180.0) / 360.0 * (1 shl zoom)
        }

        fun latToTileYFrac(lat: Double, zoom: Int): Double {
            val latRad = Math.toRadians(lat)
            return (1 - ln(tan(latRad) + 1 / cos(latRad)) / PI) / 2 * (1 shl zoom)
        }
    }
}
