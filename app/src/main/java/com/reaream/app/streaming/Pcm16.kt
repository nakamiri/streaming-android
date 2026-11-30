package com.reaream.app.streaming

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class GeneratedTonePcm(
    val pcm: ByteArray,
    val nextPhase: Double,
)

internal fun calculatePcm16Level(source: ByteArray, size: Int): Float {
    if (size <= 1) return 0f
    var sumSquares = 0.0
    var samples = 0
    var index = 0
    while (index + 1 < size) {
        val sample = ((source[index + 1].toInt() shl 8) or (source[index].toInt() and 0xFF)).toShort().toInt()
        sumSquares += sample.toDouble() * sample.toDouble()
        samples++
        index += 2
    }
    if (samples == 0) return 0f
    val rms = kotlin.math.sqrt(sumSquares / samples)
    return (rms / Short.MAX_VALUE).toFloat().coerceIn(0f, 1f)
}

internal fun generateTonePcm16(
    size: Int,
    gain: Float,
    angularStep: Double,
    phase: Double,
): GeneratedTonePcm {
    val output = ByteArray(size)
    val amplitude = (Short.MAX_VALUE * 0.25f * gain.coerceAtLeast(0f)).roundToInt()
    var currentPhase = phase
    var index = 0
    while (index + 1 < size) {
        val sample = (sin(currentPhase) * amplitude)
            .roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        output[index] = (sample and 0xFF).toByte()
        output[index + 1] = ((sample shr 8) and 0xFF).toByte()
        currentPhase += angularStep
        if (currentPhase >= 2.0 * PI) currentPhase -= 2.0 * PI
        index += 2
    }
    return GeneratedTonePcm(output, currentPhase)
}

internal fun applyGain(source: ByteArray, size: Int, gain: Float): ByteArray {
    val output = source.copyOf(size)
    if (gain == 1f) return output

    var index = 0
    while (index + 1 < size) {
        val sample = ((output[index + 1].toInt() shl 8) or (output[index].toInt() and 0xFF)).toShort().toInt()
        val scaled = (sample * gain)
            .roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        output[index] = (scaled and 0xFF).toByte()
        output[index + 1] = ((scaled shr 8) and 0xFF).toByte()
        index += 2
    }
    return output
}
