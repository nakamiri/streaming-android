package com.reaream.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class StreamClockAlignerTest {

    @Test
    fun `video that started before the connection and audio that started after it share one clock`() {
        val video = StreamClockAligner()
        val audio = StreamClockAligner()

        // The encoder had been running for 800 ms when the first frame went out 10 ms after connecting.
        assertEquals(10_000L, video.align(sourceTimeUs = 800_000L, streamTimeUs = 10_000L))
        // The first audio buffer arrived 20 ms after connecting.
        assertEquals(20_000L, audio.align(sourceTimeUs = 5_000_000L, streamTimeUs = 20_000L))
    }

    @Test
    fun `after the first sample the source clock is followed, not the wall clock`() {
        val aligner = StreamClockAligner()
        aligner.align(sourceTimeUs = 1_000L, streamTimeUs = 50_000L)

        assertEquals(73_220L, aligner.align(sourceTimeUs = 24_220L, streamTimeUs = 99_999L))
    }

    @Test
    fun `a source that restarts from zero continues at the current stream time`() {
        val aligner = StreamClockAligner()
        aligner.align(sourceTimeUs = 0L, streamTimeUs = 0L)
        aligner.align(sourceTimeUs = 600_000_000L, streamTimeUs = 600_000_000L)

        // Capture restarted: its sample counter is back near zero, 300 ms of stream time later.
        assertEquals(600_300_000L, aligner.align(sourceTimeUs = 0L, streamTimeUs = 600_300_000L))
        assertEquals(600_323_220L, aligner.align(sourceTimeUs = 23_220L, streamTimeUs = 600_400_000L))
    }

    @Test
    fun `a restart never produces a timestamp at or before the last one`() {
        val aligner = StreamClockAligner()
        aligner.align(sourceTimeUs = 0L, streamTimeUs = 0L)
        aligner.align(sourceTimeUs = 1_000_000L, streamTimeUs = 900_000L)

        assertEquals(1_000_001L, aligner.align(sourceTimeUs = 0L, streamTimeUs = 950_000L))
    }

    @Test
    fun `reset aligns again from scratch`() {
        val aligner = StreamClockAligner()
        aligner.align(sourceTimeUs = 0L, streamTimeUs = 500_000L)
        aligner.reset()

        assertEquals(0L, aligner.align(sourceTimeUs = 9_000L, streamTimeUs = 0L))
    }
}
