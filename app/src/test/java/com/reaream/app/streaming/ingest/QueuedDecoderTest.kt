package com.reaream.app.streaming.ingest

import android.media.MediaCodec
import android.media.MediaFormat
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class QueuedDecoderTest {

    private object SilentLogger : IngestLogger {
        override fun debug(message: String) = Unit
        override fun info(message: String) = Unit
        override fun warn(message: String, error: Throwable?) = Unit
        override fun error(message: String, error: Throwable?) = Unit
    }

    private class TestDecoder(codec: MediaCodec, requireKeyFrame: Boolean) :
        QueuedDecoder("Test", codec, requireKeyFrame, selected = null, log = SilentLogger) {
        init {
            startThreads()
        }

        override fun onOutputFormatChanged(format: MediaFormat) = Unit

        override fun onOutputBuffer(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = Unit
    }

    /** Timestamps of the samples that reached the codec with data. */
    private val fedPtsUs: MutableList<Long> = Collections.synchronizedList(mutableListOf())

    /** A codec whose input buffers hold [INPUT_CAPACITY] bytes and that never produces output. */
    private fun codec(): MediaCodec = mockk<MediaCodec>(relaxed = true).also { codec ->
        every { codec.dequeueInputBuffer(any()) } returns 0
        every { codec.getInputBuffer(0) } answers { ByteBuffer.allocate(INPUT_CAPACITY) }
        every { codec.queueInputBuffer(any(), any(), any(), any(), any()) } answers {
            if (arg<Int>(2) > 0) fedPtsUs += arg<Long>(3)
        }
        every { codec.dequeueOutputBuffer(any(), any()) } answers {
            Thread.sleep(10)
            MediaCodec.INFO_TRY_AGAIN_LATER
        }
    }

    private fun sample(ptsUs: Long, key: Boolean, size: Int = 4) = EncodedSample(ByteArray(size), ptsUs, key)

    private fun feed(decoder: QueuedDecoder) {
        try {
            decoder.submit(sample(1, key = true))
            decoder.submit(sample(2, key = false))
            decoder.submit(sample(3, key = false, size = INPUT_CAPACITY + 1))
            decoder.submit(sample(4, key = false))
            decoder.submit(sample(5, key = true))
            decoder.submit(sample(6, key = false))
            val deadline = System.currentTimeMillis() + 20_000
            while (6L !in fedPtsUs) {
                if (System.currentTimeMillis() > deadline) fail("Timed out, fed $fedPtsUs")
                Thread.sleep(10)
            }
        } finally {
            decoder.release()
        }
    }

    @Test
    fun `video waits for the next key frame after a sample too large for the codec`() {
        feed(TestDecoder(codec(), requireKeyFrame = true))

        assertEquals(listOf(1L, 2L, 5L, 6L), fedPtsUs.toList())
    }

    @Test
    fun `audio goes on after a sample too large for the codec`() {
        feed(TestDecoder(codec(), requireKeyFrame = false))

        assertEquals(listOf(1L, 2L, 4L, 5L, 6L), fedPtsUs.toList())
    }

    @Test
    fun `key frame that overflows the queue is kept`() {
        val inputOpen = AtomicBoolean(false)
        val inputRequests = AtomicInteger(0)
        val codec = codec()
        every { codec.dequeueInputBuffer(any()) } answers {
            inputRequests.incrementAndGet()
            if (inputOpen.get()) 0 else -1
        }
        val decoder = TestDecoder(codec, requireKeyFrame = true)
        try {
            decoder.submit(sample(1, key = true))
            // Once the input thread holds sample 1, the queue is empty and fills exactly.
            waitUntil { inputRequests.get() > 0 }
            repeat(QueuedDecoder.QUEUE_CAPACITY) { decoder.submit(sample(100L + it, key = false)) }
            decoder.submit(sample(2, key = true))
            decoder.submit(sample(3, key = false))
            inputOpen.set(true)
            waitUntil { 3L in fedPtsUs }
        } finally {
            decoder.release()
        }

        assertEquals(listOf(1L, 2L, 3L), fedPtsUs.toList())
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("Timed out, fed $fedPtsUs")
            Thread.sleep(10)
        }
    }

    private companion object {
        const val INPUT_CAPACITY = 8
    }
}
