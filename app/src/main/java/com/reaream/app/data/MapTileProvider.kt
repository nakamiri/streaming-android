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

    /** Requests a [sizePx] square map centred on [location], one tile pixel per output pixel. */
    fun updateLocation(location: Location, zoom: Int, showMarker: Boolean, sizePx: Int) {
        gate.offer(MapRequest(location.latitude, location.longitude, zoom, showMarker, sizePx))?.let(::fetch)
    }

    private fun fetch(first: MapRequest) {
        scope.launch {
            var request: MapRequest? = first
            while (request != null) {
                val map = try {
                    composeMap(request)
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

    private fun composeMap(request: MapRequest): ComposedMap {
        val layout = layoutMap(
            tileX = lngToTileXFrac(request.longitude, request.zoom),
            tileY = latToTileYFrac(request.latitude, request.zoom),
            zoom = request.zoom,
            sizePx = request.sizePx,
        )
        val map = Bitmap.createBitmap(request.sizePx, request.sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(map)
        var complete = true

        val missingPaint = Paint().apply { color = Color.LTGRAY }
        for (placement in layout.tiles) {
            val left = placement.left.toFloat()
            val top = placement.top.toFloat()
            // Past the pole there is no tile to download: the gray square is the final picture.
            val key = placement.key
            if (key == null) {
                canvas.drawRect(left, top, left + TILE_SIZE_PX, top + TILE_SIZE_PX, missingPaint)
                continue
            }
            try {
                val tile = fetchTile(key)
                canvas.drawBitmap(tile, left, top, null)
                tile.recycle()
            } catch (e: Exception) {
                complete = false
                canvas.drawRect(left, top, left + TILE_SIZE_PX, top + TILE_SIZE_PX, missingPaint)
            }
        }

        if (request.showMarker) drawMarker(canvas, layout.markerX, layout.markerY)
        return ComposedMap(map, complete)
    }

    private fun fetchTile(key: TileKey): Bitmap {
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
