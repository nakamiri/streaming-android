package com.reaream.app.data

/** What the map widget should show: centre, zoom and whether the marker is drawn. */
internal data class MapRequest(
    val latitude: Double,
    val longitude: Double,
    val zoom: Int,
    val showMarker: Boolean,
)

/** Decides which map request is fetched next; at most one fetch runs at a time. */
internal class MapRequestGate {

    private var last: MapRequest? = null
    private var hasMap = false
    private var running = false
    private var queued: MapRequest? = null

    /** Returns the request to fetch now, or null when nothing has to start. */
    @Synchronized
    fun offer(request: MapRequest): MapRequest? {
        if (running) {
            queued = request
            return null
        }
        return if (needsFetch(request)) begin(request) else null
    }

    /** Reports the end of the running fetch and returns the request to fetch next, if any. */
    @Synchronized
    fun finished(published: Boolean): MapRequest? {
        running = false
        if (published) hasMap = true
        val next = queued
        queued = null
        return if (next != null && needsFetch(next)) begin(next) else null
    }

    private fun begin(request: MapRequest): MapRequest {
        last = request
        running = true
        return request
    }

    private fun needsFetch(request: MapRequest): Boolean {
        val shown = last ?: return true
        if (!hasMap) return true
        if (shown.zoom != request.zoom || shown.showMarker != request.showMarker) return true
        val moved = distanceMeters(shown.latitude, shown.longitude, request.latitude, request.longitude)
        return moved >= MIN_MOVE_M
    }

    private companion object {
        const val MIN_MOVE_M = 30.0
    }
}
