package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException

class RtmpChunkReaderTest {

    @Test
    fun `reassembles a message split into several chunks`() {
        val payload = ByteArray(300) { it.toByte() }
        val out = ByteArrayOutputStream()
        RtmpChunkWriter(out).write(6, RtmpMessageType.VIDEO, 1, 40, payload)

        val message = RtmpChunkReader(ByteArrayInputStream(out.toByteArray())).readMessage()

        assertEquals(6, message.chunkStreamId)
        assertEquals(RtmpMessageType.VIDEO, message.typeId)
        assertEquals(1, message.messageStreamId)
        assertEquals(40L, message.timestamp)
        assertArrayEquals(payload, message.payload)
    }

    @Test
    fun `applies timestamp deltas for fmt 1, 2 and 3 headers`() {
        val bytes = byteArrayOf(
            // fmt 0, csid 4: ts 1000, len 1, type 9, msid 1
            0x04, 0x00, 0x03, 0xE8.toByte(), 0x00, 0x00, 0x01, 0x09, 0x01, 0x00, 0x00, 0x00, 0x11,
            // fmt 1: delta 40, len 2, type 9
            0x44, 0x00, 0x00, 0x28, 0x00, 0x00, 0x02, 0x09, 0x21, 0x22,
            // fmt 2: delta 50 (length 2 reused)
            0x84.toByte(), 0x00, 0x00, 0x32, 0x31, 0x32,
            // fmt 3: new message, previous delta 50 again
            0xC4.toByte(), 0x41, 0x42,
        )
        val reader = RtmpChunkReader(ByteArrayInputStream(bytes))

        val messages = List(4) { reader.readMessage() }

        assertEquals(listOf(1000L, 1040L, 1090L, 1140L), messages.map { it.timestamp })
        assertArrayEquals(byteArrayOf(0x11), messages[0].payload)
        assertArrayEquals(byteArrayOf(0x41, 0x42), messages[3].payload)
        assertTrue(messages.all { it.messageStreamId == 1 })
    }

    @Test
    fun `reads extended timestamps on every chunk of a message`() {
        val payload = ByteArray(200) { (it * 3).toByte() }
        val out = ByteArrayOutputStream()
        RtmpChunkWriter(out).write(5, RtmpMessageType.AUDIO, 1, 0x01000000, payload)

        val message = RtmpChunkReader(ByteArrayInputStream(out.toByteArray())).readMessage()

        assertEquals(0x01000000L, message.timestamp)
        assertArrayEquals(payload, message.payload)
    }

    @Test
    fun `honours a larger chunk size`() {
        val payload = ByteArray(5000) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        RtmpChunkWriter(out).apply { chunkSize = 4096 }.write(6, RtmpMessageType.VIDEO, 1, 0, payload)
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray())).apply { chunkSize = 4096 }

        assertArrayEquals(payload, reader.readMessage().payload)
    }

    @Test
    fun `interleaved chunk streams are reassembled independently`() {
        val video = ByteArray(200) { 1 }
        val audio = byteArrayOf(9, 9, 9)
        val out = ByteArrayOutputStream()
        val videoBytes = ByteArrayOutputStream().also { RtmpChunkWriter(it).write(6, RtmpMessageType.VIDEO, 1, 0, video) }
            .toByteArray()
        val audioBytes = ByteArrayOutputStream().also { RtmpChunkWriter(it).write(4, RtmpMessageType.AUDIO, 1, 0, audio) }
            .toByteArray()
        // First video chunk (12-byte header + 128 bytes), the whole audio message, then the rest of the video.
        out.write(videoBytes, 0, 12 + 128)
        out.write(audioBytes)
        out.write(videoBytes, 12 + 128, videoBytes.size - 12 - 128)
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()))

        val first = reader.readMessage()
        val second = reader.readMessage()

        assertEquals(RtmpMessageType.AUDIO, first.typeId)
        assertArrayEquals(audio, first.payload)
        assertEquals(RtmpMessageType.VIDEO, second.typeId)
        assertArrayEquals(video, second.payload)
    }

    @Test(expected = EOFException::class)
    fun `end of stream raises EOFException`() {
        RtmpChunkReader(ByteArrayInputStream(ByteArray(0))).readMessage()
    }
}
