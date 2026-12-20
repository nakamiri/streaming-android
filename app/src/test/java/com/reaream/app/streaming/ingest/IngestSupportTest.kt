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
    fun `playout clock re-anchors after a timestamp jump`() {
        val clock = PlayoutClock(latencyNs = 80_000_000L, resyncThresholdNs = 500_000_000L)
        clock.renderTimeNs(ptsUs = 0, nowNs = 0)

        val afterJump = clock.renderTimeNs(ptsUs = 90_000_000, nowNs = 2_010_000_000L)

        assertEquals(2_090_000_000L, afterJump)
    }

    /** Replays the decoder output loop: a frame reaches the clock once it has arrived and the previous one was released. */
    private fun playOut(clock: PlayoutClock, frames: List<Pair<Long, Long>>): List<Long> {
        var freeAtNs = 0L
        return frames.map { (ptsUs, arrivalNs) ->
            val target = clock.renderTimeNs(ptsUs, maxOf(arrivalNs, freeAtNs))
            freeAtNs = target + 2_000_000L
            target
        }
    }

    private val frameUs = 33_333L

    @Test
    fun `playout clock catches up after a stall that ends in a burst`() {
        val clock = PlayoutClock(latencyNs = 80_000_000L, resyncThresholdNs = 500_000_000L)
        // Frames 30..89 are captured during a 2 s Wi-Fi stall and all arrive when it ends.
        val frames = (0 until 150).map { i ->
            val liveArrivalNs = i * frameUs * 1000L
            i * frameUs to if (i in 30..89) 89 * frameUs * 1000L else liveArrivalNs
        }

        val targets = playOut(clock, frames)

        val delaysNs = frames.zip(targets).takeLast(30).map { (frame, target) -> target - frame.second }
        assertEquals(List(30) { 80_000_000L }, delaysNs)
    }

    @Test
    fun `playout clock re-anchors when timestamps stood still during a stall`() {
        val clock = PlayoutClock(latencyNs = 80_000_000L, resyncThresholdNs = 500_000_000L)
        // The publisher paused for 2 s and then goes on with the next timestamp.
        val frames = (0 until 150).map { i ->
            i * frameUs to i * frameUs * 1000L + if (i >= 30) 2_000_000_000L else 0L
        }

        val targets = playOut(clock, frames)

        val delaysNs = frames.zip(targets).map { (frame, target) -> target - frame.second }
        assertTrue("got $delaysNs", delaysNs.all { it in 0L..80_000_000L })
        assertEquals(List(30) { 80_000_000L }, delaysNs.takeLast(30))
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
    fun `a hotspot on another wlan comes before the Wi-Fi connection`() {
        val ranked = IngestAddresses.rankReceiveAddresses(
            listOf(
                IngestAddresses.InterfaceAddress("wlan0", "192.168.1.20", isWifiClient = true),
                IngestAddresses.InterfaceAddress("wlan2", "10.0.0.1"),
            ),
        )

        assertEquals(listOf("10.0.0.1", "192.168.1.20"), ranked)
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

        // A Wi-Fi pause of several hundred ms is waited out.
        assertEquals(0L, pacer.silenceFramesNeeded(elapsedNs = 900_000_000L, framesCaptured = 0))
        assertEquals(0L, pacer.silenceFramesNeeded(elapsedNs = 1_000_000_000L, framesCaptured = 0))
        // 1.5 s elapsed, nothing received: fill up to 100 ms behind real time.
        assertEquals(61_740L, pacer.silenceFramesNeeded(elapsedNs = 1_500_000_000L, framesCaptured = 0))
        assertEquals(0L, pacer.silenceFramesNeeded(elapsedNs = 1_500_000_000L, framesCaptured = 61_740))
    }

    @Test
    fun `audio pacer drops input that runs far ahead of real time`() {
        val pacer = ExternalAudioPacer(sampleRate = 44_100)

        assertEquals(1024, pacer.framesToDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 23_000, frames = 1024))
    }

    @Test
    fun `audio pacer trims a small share while ahead of the target`() {
        val pacer = ExternalAudioPacer(sampleRate = 44_100)

        assertEquals(0, pacer.framesToDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 4_410, frames = 1024))
        // 400 ms ahead: 1 frame in 20.
        assertEquals(51, pacer.framesToDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 17_640, frames = 1024))
        // Just over the target: never more than the excess.
        assertEquals(9, pacer.framesToDrop(elapsedNs = 1_000_000_000L, framesCaptured = 44_100 + 4_420, frames = 1024))
    }

    @Test
    fun `frames are dropped spread over the buffer`() {
        val pcm = pcm16(*IntArray(10) { it })

        assertArrayEquals(pcm16(0, 1, 2, 3, 5, 6, 7, 8), dropFramesEvenly(pcm, frames = 10, bytesPerFrame = 2, drop = 2))
        assertArrayEquals(pcm, dropFramesEvenly(pcm, frames = 10, bytesPerFrame = 2, drop = 0))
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
