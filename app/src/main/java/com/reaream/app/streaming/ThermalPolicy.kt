package com.reaream.app.streaming

/** How far a live stream is cut back for heat; each level includes the ones before it. */
internal enum class ThermalLevel {
    NORMAL,

    /** Slower on-screen preview and a lower video bitrate. */
    REDUCED,

    /** The camera also captures at no more than 30 fps. */
    LOW_FPS,
}

/**
 * Turns the device's thermal status (PowerManager.THERMAL_STATUS_*) into a [ThermalLevel].
 * Rises at once. Falls back to NORMAL only after the status has stayed at [RELEASE_STATUS] or below for [holdNs]:
 * every change of frame rate disturbs the picture, so the level must not flip at a threshold.
 */
internal class ThermalPolicy(private val holdNs: Long) {
    var level = ThermalLevel.NORMAL
        private set
    private var coolSinceNs = NOT_COOL

    fun reset() {
        level = ThermalLevel.NORMAL
        coolSinceNs = NOT_COOL
    }

    fun update(status: Int, nowNs: Long): ThermalLevel {
        val wanted = when {
            status >= STATUS_CRITICAL -> ThermalLevel.LOW_FPS
            status >= STATUS_SEVERE -> ThermalLevel.REDUCED
            else -> ThermalLevel.NORMAL
        }
        if (wanted > level) level = wanted
        if (level == ThermalLevel.NORMAL || status > RELEASE_STATUS) {
            coolSinceNs = NOT_COOL
            return level
        }
        if (coolSinceNs == NOT_COOL) coolSinceNs = nowNs
        if (nowNs - coolSinceNs >= holdNs) reset()
        return level
    }

    companion object {
        const val STATUS_SEVERE = 3
        const val STATUS_CRITICAL = 4

        /** THERMAL_STATUS_LIGHT. */
        const val RELEASE_STATUS = 1
        private const val NOT_COOL = Long.MIN_VALUE
    }
}
