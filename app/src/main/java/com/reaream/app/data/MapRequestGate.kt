package com.reaream.app.data

import kotlin.math.min

/** What the map widget should show: centre, zoom, whether the marker is drawn, and the side in pixels. */
internal data class MapRequest(
    val latitude: Double,
    val longitude: Double,
    val zoom: Int,
    val showMarker: Boolean,
    val sizePx: Int,
)

internal sealed interface MapNext {
    data class Fetch(val request: MapRequest) : MapNext
    data class RetryAfter(val delayMs: Long, val ticket: Int) : MapNext
}

/** Decides which map request is fetched next; at most one fetch runs at a time. */
internal class MapRequestGate {

    private var last: MapRequest? = null
    private var running = false
    private var queued: MapRequest? = null
    private var failures = 0
    private var lastTicket = 0
    private var waitingTicket: Int? = null

    /** Returns the request to fetch now, or null when nothing has to start. */
    @Synchronized
    fun offer(request: MapRequest): MapRequest? {
        if (running) {
            queued = request
            return null
        }
        if (!isDifferentMap(request)) return null
        failures = 0
        return begin(request)
    }

    /** Reports the end of the running fetch and says what to do next, if anything. */
    @Synchronized
    fun finished(complete: Boolean): MapNext? {
        running = false
        val next = queued
        queued = null
        if (next != null && isDifferentMap(next)) {
            failures = 0
            return MapNext.Fetch(begin(next))
        }
        if (complete) {
            failures = 0
            return null
        }
        val delayMs = RETRY_DELAYS_MS[min(failures, RETRY_DELAYS_MS.lastIndex)]
        failures++
        val ticket = ++lastTicket
        waitingTicket = ticket
        return MapNext.RetryAfter(delayMs, ticket)
    }

    /** Returns the request to fetch again when the retry announced with [ticket] is still wanted. */
    @Synchronized
    fun retryDue(ticket: Int): MapRequest? {
        if (running || waitingTicket != ticket) return null
        return last?.let(::begin)
    }

    private fun begin(request: MapRequest): MapRequest {
        last = request
        running = true
        waitingTicket = null
        return request
    }

    private fun isDifferentMap(request: MapRequest): Boolean {
        val shown = last ?: return true
        if (shown.zoom != request.zoom || shown.showMarker != request.showMarker) return true
        if (shown.sizePx != request.sizePx) return true
        val moved = distanceMeters(shown.latitude, shown.longitude, request.latitude, request.longitude)
        return moved >= MIN_MOVE_M
    }

    private companion object {
        const val MIN_MOVE_M = 30.0
        val RETRY_DELAYS_MS = longArrayOf(5_000L, 15_000L, 60_000L)
    }
}
