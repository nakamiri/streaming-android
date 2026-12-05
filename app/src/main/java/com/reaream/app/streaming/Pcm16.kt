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

/** Copies each mono PCM16 sample to both channels of an interleaved stereo buffer. */
internal fun monoToStereoPcm16(source: ByteArray, size: Int): ByteArray {
    val samples = size / 2
    val output = ByteArray(samples * 4)
    for (i in 0 until samples) {
        val lo = source[i * 2]
        val hi = source[i * 2 + 1]
        output[i * 4] = lo
        output[i * 4 + 1] = hi
        output[i * 4 + 2] = lo
        output[i * 4 + 3] = hi
    }
    return output
}

/** Averages the two channels of an interleaved stereo PCM16 buffer. */
internal fun stereoToMonoPcm16(source: ByteArray, size: Int): ByteArray {
    val frames = size / 4
    val output = ByteArray(frames * 2)
    for (i in 0 until frames) {
        val left = ((source[i * 4 + 1].toInt() shl 8) or (source[i * 4].toInt() and 0xFF)).toShort().toInt()
        val right = ((source[i * 4 + 3].toInt() shl 8) or (source[i * 4 + 2].toInt() and 0xFF)).toShort().toInt()
        val mixed = (left + right) / 2
        output[i * 2] = (mixed and 0xFF).toByte()
        output[i * 2 + 1] = ((mixed shr 8) and 0xFF).toByte()
    }
    return output
}
