package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test

class IngestSupportTest {

    @Test
    fun `mono resampler averages stereo channels at the same rate`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 1)
        val stereo = pcm16(1000, 3000, -2000, -4000, 500, 1500)

        val first = resampler.convert(stereo, stereo.size, 44_100, 2)
        val second = resampler.convert(pcm16(0, 0), 4, 44_100, 2)

        // The last input sample is held back for interpolation and comes out with the next buffer.
        assertArrayEquals(shortArrayOf(2000, -3000), toShorts(first))
        assertArrayEquals(shortArrayOf(1000), toShorts(second))
    }

    @Test
    fun `stereo resampler keeps left and right apart`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 2)
        val stereo = pcm16(1000, 3000, -2000, -4000, 500, 1500)

        val first = resampler.convert(stereo, stereo.size, 44_100, 2)
        val second = resampler.convert(pcm16(0, 0), 4, 44_100, 2)

        assertArrayEquals(shortArrayOf(1000, 3000, -2000, -4000), toShorts(first))
        assertArrayEquals(shortArrayOf(500, 1500), toShorts(second))
    }

    @Test
    fun `stereo resampler copies a mono source to both channels`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 2)

        val out = resampler.convert(pcm16(100, -200, 300), 6, 44_100, 1)

        assertArrayEquals(shortArrayOf(100, 100, -200, -200), toShorts(out))
    }

    @Test
    fun `stereo resampler keeps the first two of more channels`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 2)
        val sixChannels = pcm16(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12)

        val out = resampler.convert(sixChannels, sixChannels.size, 44_100, 6)

        assertArrayEquals(shortArrayOf(1, 2), toShorts(out))
    }

    @Test
    fun `resampler converts 48k to about 44_1k across buffers`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 1)
        val buffer = pcm16(*IntArray(4800) { 100 })
        var outputSamples = 0
        repeat(10) { outputSamples += resampler.convert(buffer, buffer.size, 48_000, 1).size / 2 }

        // 48000 input samples -> 44100 output samples (+/- interpolation edge)
        assertTrue("got $outputSamples", outputSamples in 44_098..44_102)
    }

    @Test
    fun `stereo resampler converts 48k stereo to 44_1k stereo frames`() {
        val resampler = PcmResampler(targetSampleRate = 44_100, targetChannels = 2)
        val buffer = pcm16(*IntArray(9600) { if (it % 2 == 0) 100 else -100 })
        var frames = 0
        var last = ShortArray(0)
        repeat(10) {
            val out = resampler.convert(buffer, buffer.size, 48_000, 2)
            frames += out.size / 4
            last = toShorts(out)
        }

        assertTrue("got $frames", frames in 44_098..44_102)
        assertEquals(100.toShort(), last[last.size - 2])
        assertEquals((-100).toShort(), last[last.size - 1])
    }

    @Test
    fun `playout clock paces frames relative to the first one`() {
        val clock = PlayoutClock(latencyNs = 80_000_000L, resyncThresholdNs = 500_000_000L)
        val start = 1_000_000_000L

        val first = clock.renderTimeNs(ptsUs = 0, nowNs = start)
        val second = clock.renderTimeNs(ptsUs = 33_333, nowNs = start + 5_000_000L)

        assertEquals(start + 80_000_000L, first)
        assertEquals(start + 80_000_000L + 33_333_000L, second)
    }

    @Test
    fun `playout clock re-anchors after a stall or a timestamp jump`() {
        val clock = PlayoutClock(latencyNs = 80_000_000L, resyncThresholdNs = 500_000_000L)
        clock.renderTimeNs(ptsUs = 0, nowNs = 0)

        val afterStall = clock.renderTimeNs(ptsUs = 33_333, nowNs = 2_000_000_000L)
        val afterJump = clock.renderTimeNs(ptsUs = 90_000_000, nowNs = 2_010_000_000L)

        assertEquals(2_080_000_000L, afterStall)
        assertEquals(2_090_000_000L, afterJump)
    }

    @Test
    fun `hotspot addresses come first and mobile data is excluded`() {
        val ranked = IngestAddresses.rankReceiveAddresses(
            listOf(
                IngestAddresses.InterfaceAddress("rmnet_data0", "10.20.30.40"),
                IngestAddresses.InterfaceAddress("wlan0", "192.168.1.20"),
                IngestAddresses.InterfaceAddress("lo", "127.0.0.1"),
                IngestAddresses.InterfaceAddress("ap0", "192.168.43.1"),
                IngestAddresses.InterfaceAddress("wlan1", "169.254.10.1"),
            ),
        )

        assertEquals(listOf("192.168.43.1", "192.168.1.20"), ranked)
    }

    @Test
    fun `receive URL uses live app and default stream key`() {
        assertEquals("rtmp://192.168.43.1:1935/live/stream", IngestAddresses.buildUrl("192.168.43.1", 1935))
        assertEquals(IngestAddresses.MIN_PORT, IngestAddresses.clampPort(80))
    }

    @Test
    fun `portrait sources get a portrait encoder`() {
        assertEquals(90, encoderOrientationForSource(1080, 1920))
        assertEquals(0, encoderOrientationForSource(1920, 1080))
        assertEquals(0, encoderOrientationForSource(0, 0))
    }

    @Test
    fun `audio pacer fills silence only after a real gap`() {
        val pacer = ExternalAudioPacer(sampleRate = 44_100)

        assertEquals(0L, pacer.silenceFramesNeeded(elapsedNs = 200_000_000L, framesCaptured = 0))
        // 1 s elapsed, nothing received: fill up to 100 ms behind real time.
        assertEquals(39_690L, pacer.silenceFramesNeeded(elapsedNs = 1_000_000_000L, framesCaptured = 0))
        assertEquals(0L, pacer.silenceFramesNeeded(elapsedNs = 1_000_000_000L, framesCaptured = 39_690))
    }

    @Test
    fun `audio pacer drops input that runs far ahead of real time`() {
        val pacer = ExternalAudioPacer(sampleRate = 44_100)

        assertFalse(pacer.shouldDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 22_000))
        assertTrue(pacer.shouldDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 23_000))
    }

    private fun pcm16(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, value ->
            out[index * 2] = (value and 0xFF).toByte()
            out[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun toShorts(bytes: ByteArray): ShortArray =
        ShortArray(bytes.size / 2) { ((bytes[it * 2 + 1].toInt() shl 8) or (bytes[it * 2].toInt() and 0xFF)).toShort() }
}
