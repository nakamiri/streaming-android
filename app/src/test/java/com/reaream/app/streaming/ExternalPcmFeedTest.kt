package com.reaream.app.streaming

import com.reaream.app.streaming.ingest.ExternalAudioPacer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalPcmFeedTest {

    private class Emitted(val pcm: ByteArray, val timestampUs: Long, val inputLevel: Float, val outputLevel: Float)

    private val sampleRate = 44_100
    private var nowNs = 1_000_000_000L
    private var muted = false
    private var gain = 1f
    private val emitted = mutableListOf<Emitted>()

    private val feed = ExternalPcmFeed(
        sampleRate = sampleRate,
        pacer = ExternalAudioPacer(
            sampleRate = sampleRate,
            maxLagNs = 300_000_000L,
            targetLagNs = 100_000_000L,
            maxLeadNs = 500_000_000L,
        ),
        nanoTime = { nowNs },
        isMuted = { muted },
        gain = { gain },
        onAudioData = { pcm, ts, input, output -> emitted += Emitted(pcm, ts, input, output) },
    )

    private fun advanceMs(ms: Long) {
        nowNs += ms * 1_000_000L
    }

    /** [frames] stereo frames, as the ingest decoder delivers them. */
    private fun stereo(frames: Int, left: Int, right: Int): ByteArray = ByteArray(frames * 4).also {
        for (i in 0 until frames) {
            it[i * 4] = (left and 0xFF).toByte()
            it[i * 4 + 1] = ((left shr 8) and 0xFF).toByte()
            it[i * 4 + 2] = (right and 0xFF).toByte()
            it[i * 4 + 3] = ((right shr 8) and 0xFF).toByte()
        }
    }

    /** [frames] stereo frames with the same value on both channels. */
    private fun pcm(frames: Int, sample: Int = 1000): ByteArray = stereo(frames, sample, sample)

    private fun sample(bytes: ByteArray, index: Int): Int =
        ((bytes[index * 2 + 1].toInt() shl 8) or (bytes[index * 2].toInt() and 0xFF)).toShort().toInt()

    @Test
    fun `pushes are ignored until started and after stop`() {
        feed.push(pcm(441))
        feed.start()
        feed.stop()
        feed.push(pcm(441))
        advanceMs(1_000)
        feed.fillSilence()

        assertTrue(emitted.isEmpty())
        assertFalse(feed.isActive)
    }

    @Test
    fun `timestamps count emitted samples`() {
        feed.start()

        feed.push(pcm(441))
        feed.push(pcm(882))
        feed.push(pcm(441))

        assertEquals(listOf(0L, 10_000L, 30_000L), emitted.map { it.timestampUs })
    }

    @Test
    fun `partial trailing frame is dropped and empty input emits nothing`() {
        feed.start()

        feed.push(pcm(441) + byteArrayOf(7, 8, 9))
        feed.push(byteArrayOf(1, 2, 3))
        feed.push(ByteArray(0))

        assertEquals(441 * 4, emitted.single().pcm.size)
    }

    @Test
    fun `no silence while the camera keeps up`() {
        feed.start()
        repeat(50) {
            advanceMs(20)
            feed.push(pcm(882))
            feed.fillSilence()
        }

        assertEquals(50, emitted.size)
        assertTrue(emitted.all { e -> e.pcm.any { it != 0.toByte() } })
    }

    @Test
    fun `silence fills a gap when the camera audio stalls`() {
        feed.start()
        feed.push(pcm(4_410)) // 100 ms
        advanceMs(250)
        feed.fillSilence()
        assertEquals("within the allowed lag", 1, emitted.size)

        advanceMs(160) // 410 ms elapsed, 100 ms emitted: more than 300 ms behind
        feed.fillSilence()

        val silence = emitted.last()
        assertTrue(silence.pcm.all { it == 0.toByte() })
        assertEquals(100_000L, silence.timestampUs)
        // Catches up to 100 ms behind real time: 410 - 100 - 100 = 210 ms.
        assertEquals(9_261 * 4, silence.pcm.size)
        assertEquals(0f, silence.inputLevel)

        feed.push(pcm(441))
        assertEquals(310_000L, emitted.last().timestampUs)
    }

    @Test
    fun `a Wi-Fi pause followed by a burst leaves no hole with the default pacer`() {
        val logs = mutableListOf<String>()
        val defaultFeed = ExternalPcmFeed(
            sampleRate = sampleRate,
            pacer = ExternalAudioPacer(sampleRate = sampleRate),
            nanoTime = { nowNs },
            isMuted = { false },
            gain = { 1f },
            onAudioData = { pcm, ts, input, output -> emitted += Emitted(pcm, ts, input, output) },
            log = { logs += it },
        )
        defaultFeed.start()
        // 10 s of 20 ms buffers, with a 400 ms pause every 2 s whose audio then arrives at once.
        repeat(5) {
            repeat(80) {
                advanceMs(20)
                defaultFeed.push(pcm(882))
                defaultFeed.fillSilence()
            }
            repeat(20) {
                advanceMs(20)
                defaultFeed.fillSilence()
            }
            defaultFeed.push(pcm(882 * 20))
        }

        assertTrue(emitted.none { e -> e.pcm.all { it == 0.toByte() } })
        assertEquals(sampleRate * 10L * 4, emitted.sumOf { it.pcm.size.toLong() })
        assertTrue(logs.toString(), logs.isEmpty())
    }

    @Test
    fun `stalls and trimming are logged once each`() {
        val logs = mutableListOf<String>()
        val loggingFeed = ExternalPcmFeed(
            sampleRate = sampleRate,
            pacer = ExternalAudioPacer(sampleRate = sampleRate, maxLagNs = 300_000_000L),
            nanoTime = { nowNs },
            isMuted = { false },
            gain = { 1f },
            onAudioData = { pcm, ts, input, output -> emitted += Emitted(pcm, ts, input, output) },
            log = { logs += it },
        )
        loggingFeed.start()
        advanceMs(410)
        loggingFeed.fillSilence()
        loggingFeed.fillSilence()
        assertEquals(listOf("Source audio stalled: inserted 310 ms of silence"), logs)

        // The stalled 400 ms arrive at once, on top of the silence: 300 ms ahead of real time.
        loggingFeed.push(pcm(17_640))
        loggingFeed.push(pcm(1_024))
        loggingFeed.push(pcm(1_024))
        assertEquals(2, logs.size)
        assertTrue(logs[1], logs[1].startsWith("Source audio 300 ms ahead"))
    }

    @Test
    fun `a long stall is filled one second at a time`() {
        feed.start()
        advanceMs(10_000)

        feed.fillSilence()
        feed.fillSilence()

        assertEquals(listOf(sampleRate * 4, sampleRate * 4), emitted.map { it.pcm.size })
        assertEquals(1_000_000L, emitted[1].timestampUs)
    }

    @Test
    fun `input that runs too far ahead of real time is dropped`() {
        feed.start()
        feed.push(pcm(22_491)) // 510 ms at once

        feed.push(pcm(441))
        assertEquals(1, emitted.size)

        advanceMs(100) // 410 ms ahead: only trimmed
        feed.push(pcm(441))
        assertEquals((441 - 22) * 4, emitted.last().pcm.size)
    }

    @Test
    fun `audio that stays ahead after a burst returns to the target lead`() {
        feed.start()
        feed.push(pcm(22_050)) // 500 ms burst, then the source keeps real time
        repeat(1_000) {
            advanceMs(20)
            feed.push(pcm(882))
        }

        val emittedFrames = emitted.sumOf { it.pcm.size / 4 }.toLong()
        val leadMs = emittedFrames * 1_000 / sampleRate - 20_000
        assertTrue("lead $leadMs ms", leadMs in 100..125)
    }

    @Test
    fun `mute sends silence but still reports the camera level`() {
        feed.start()
        muted = true

        feed.push(pcm(441, sample = 16_384))

        val e = emitted.single()
        assertTrue(e.pcm.all { it == 0.toByte() })
        assertEquals(0.5f, e.inputLevel, 0.01f)
        assertEquals(0f, e.outputLevel)
    }

    @Test
    fun `gain scales the camera audio and its output level`() {
        feed.start()
        gain = 0.5f

        feed.push(pcm(441, sample = 16_000))

        val e = emitted.single()
        assertEquals(8_000, sample(e.pcm, 0))
        assertEquals(8_000, sample(e.pcm, 881))
        assertEquals(e.inputLevel / 2, e.outputLevel, 0.001f)
    }

    @Test
    fun `gain does not modify the caller's buffer`() {
        feed.start()
        gain = 2f
        val input = pcm(10, sample = 1_000)
        val copy = input.copyOf()

        feed.push(input)

        assertArrayEquals(copy, input)
        assertEquals(2_000, sample(emitted.single().pcm, 0))
    }

    @Test
    fun `stereo input keeps its channels apart`() {
        feed.start(outputChannels = 2)

        feed.push(stereo(10, left = 1_000, right = -3_000))

        val e = emitted.single()
        assertEquals(40, e.pcm.size)
        assertEquals(1_000, sample(e.pcm, 0))
        assertEquals(-3_000, sample(e.pcm, 1))
        assertEquals(1_000, sample(e.pcm, 18))
        assertEquals(-3_000, sample(e.pcm, 19))
    }

    @Test
    fun `mono output downmixes and keeps the same timeline`() {
        feed.start(outputChannels = 1)

        feed.push(stereo(441, left = 1_000, right = 3_000))
        feed.push(stereo(441, left = 1_000, right = 3_000))

        assertEquals(listOf(882, 882), emitted.map { it.pcm.size })
        assertEquals(2_000, sample(emitted[0].pcm, 0))
        assertEquals(listOf(0L, 10_000L), emitted.map { it.timestampUs })
    }

    @Test
    fun `mono output fills silence in mono frames`() {
        feed.start(outputChannels = 1)
        advanceMs(10_000)

        feed.fillSilence()

        assertEquals(sampleRate * 2, emitted.single().pcm.size)
    }

    @Test
    fun `restart begins a new timeline`() {
        feed.start()
        feed.push(pcm(44_100))
        feed.stop()
        advanceMs(5_000)

        feed.start()
        feed.push(pcm(441))

        assertEquals(0L, emitted.last().timestampUs)
        assertTrue(feed.isActive)
    }
}
