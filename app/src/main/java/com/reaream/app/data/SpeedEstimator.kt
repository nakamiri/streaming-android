package com.reaream.app.data

import kotlin.math.max

/** One location fix, reduced to what the speed estimate needs. */
internal data class SpeedFix(
    val provider: String,
    val latitude: Double,
    val longitude: Double,
    /** Monotonic time the fix was taken. */
    val timeMs: Long,
    /** Null when the fix carries no accuracy. */
    val accuracyM: Float?,
    /** Null when the fix carries no speed. */
    val speedMps: Float?,
)

/** Turns a stream of fixes from several providers into one speed in km/h. */
internal class SpeedEstimator {

    // Per provider: two providers place a still phone metres apart, which is not movement.
    private val anchors = HashMap<String, SpeedFix>()
    private var lastReportedSpeedTimeMs: Long? = null
    private var currentKmh = 0f

    fun update(fix: SpeedFix): Float {
        val distanceKmh = distanceSpeedKmh(fix)
        val reported = fix.speedMps
        if (reported != null) {
            lastReportedSpeedTimeMs = fix.timeMs
            currentKmh = if (reported >= MIN_REPORTED_SPEED_MPS) reported * 3.6f else 0f
        } else if (!hasRecentReportedSpeed(fix.timeMs) && distanceKmh != null) {
            currentKmh = distanceKmh
        }
        return currentKmh
    }

    /** Call when fixes stop arriving. */
    fun markStationary() {
        currentKmh = 0f
        lastReportedSpeedTimeMs = null
    }

    private fun hasRecentReportedSpeed(nowMs: Long): Boolean {
        val last = lastReportedSpeedTimeMs ?: return false
        return nowMs - last <= REPORTED_SPEED_HOLD_MS
    }

    /** Speed from the distance to this provider's anchor, or null when there is nothing to measure against. */
    private fun distanceSpeedKmh(fix: SpeedFix): Float? {
        val anchor = anchors[fix.provider]
        if (anchor == null) {
            anchors[fix.provider] = fix
            return null
        }
        val elapsedMs = fix.timeMs - anchor.timeMs
        if (elapsedMs < MIN_ELAPSED_MS) return null

        val moved = distanceMeters(anchor.latitude, anchor.longitude, fix.latitude, fix.longitude)
        // Each fix can be off by its own accuracy, so anything inside the sum may be jitter.
        val jitterM = max(MIN_MOVEMENT_M, (anchor.accuracyM ?: 0f) + (fix.accuracyM ?: 0f))
        if (moved > jitterM) {
            anchors[fix.provider] = fix
            return (moved / (elapsedMs / 1000.0) * 3.6).toFloat()
        }
        // Keeping the anchor lets slow movement add up; dropping an old one keeps slow drift from adding up.
        if (elapsedMs > ANCHOR_MAX_AGE_MS) anchors[fix.provider] = fix
        return 0f
    }

    private companion object {
        const val MIN_REPORTED_SPEED_MPS = 0.5f
        const val REPORTED_SPEED_HOLD_MS = 5_000L
        const val MIN_ELAPSED_MS = 500L
        const val MIN_MOVEMENT_M = 1f
        const val ANCHOR_MAX_AGE_MS = 15_000L
    }
}
