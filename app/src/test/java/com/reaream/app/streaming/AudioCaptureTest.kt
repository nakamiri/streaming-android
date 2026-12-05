package com.reaream.app.streaming

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCaptureTest {

    @Test
    fun `applyGain scales pcm16 samples`() {
        val pcm = byteArrayOf(
            0xE8.toByte(), 0x03, // 1000
            0x18, 0xFC.toByte(), // -1000
        )

        val result = applyGain(pcm, pcm.size, 0.5f)

        assertArrayEquals(
            byteArrayOf(
                0xF4.toByte(), 0x01, // 500
                0x0C, 0xFE.toByte(), // -500
            ),
            result,
        )
    }

    @Test
    fun `applyGain clamps pcm16 overflow`() {
        val pcm = byteArrayOf(
            0xFF.toByte(), 0x7F, // 32767
            0x00, 0x80.toByte(), // -32768
        )

        val result = applyGain(pcm, pcm.size, 2f)

        assertArrayEquals(pcm, result)
    }

    @Test
    fun `generateTonePcm16 produces non-silent pcm and advances phase`() {
        val generated = generateTonePcm16(
            size = 16,
            gain = 1f,
            angularStep = Math.PI / 4,
            phase = 0.0,
        )

        assertEquals(16, generated.pcm.size)
        assertFalse(generated.pcm.all { it == 0.toByte() })
        assertEquals(0.0, generated.nextPhase, 0.0001)
    }

    @Test
    fun `calculatePcm16Level returns zero for silence`() {
        assertEquals(0f, calculatePcm16Level(ByteArray(8), 8), 0.0001f)
    }

    @Test
    fun `calculatePcm16Level detects non-zero pcm`() {
        val pcm = byteArrayOf(
            0xE8.toByte(), 0x03,
            0x18, 0xFC.toByte(),
        )

        val level = calculatePcm16Level(pcm, pcm.size)

        assertTrue(level > 0f)
    }

    @Test
    fun `monoToStereoPcm16 copies each sample to both channels`() {
        val mono = byteArrayOf(0x10, 0x01, 0xF0.toByte(), 0xFF.toByte(), 0x7F)

        val stereo = monoToStereoPcm16(mono, mono.size)

        assertArrayEquals(
            byteArrayOf(0x10, 0x01, 0x10, 0x01, 0xF0.toByte(), 0xFF.toByte(), 0xF0.toByte(), 0xFF.toByte()),
            stereo,
        )
    }

    @Test
    fun `stereoToMonoPcm16 averages left and right`() {
        // (1000, 3000), (-2000, -4000), then a partial frame that is dropped
        val stereo = byteArrayOf(
            0xE8.toByte(), 0x03, 0xB8.toByte(), 0x0B,
            0x30, 0xF8.toByte(), 0x60, 0xF0.toByte(),
            0x01, 0x02,
        )

        val mono = stereoToMonoPcm16(stereo, stereo.size)

        assertEquals(4, mono.size)
        assertEquals(2000, ((mono[1].toInt() shl 8) or (mono[0].toInt() and 0xFF)).toShort().toInt())
        assertEquals(-3000, ((mono[3].toInt() shl 8) or (mono[2].toInt() and 0xFF)).toShort().toInt())
    }
}
