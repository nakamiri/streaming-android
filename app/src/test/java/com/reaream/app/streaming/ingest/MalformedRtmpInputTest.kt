package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * The receive port is open to anyone on the hotspot, so broken or hostile input must end
 * the connection with an exception (handled by the server) instead of crashing or hanging.
 */
class MalformedRtmpInputTest {

    private fun fmt0Header(chunkStreamId: Int, length: Int, typeId: Int = RtmpMessageType.VIDEO) = byteArrayOf(
        chunkStreamId.toByte(),
        0, 0, 0,
        (length shr 16).toByte(), (length shr 8).toByte(), length.toByte(),
        typeId.toByte(),
        1, 0, 0, 0,
    )

    private fun runSession(bytes: ByteArray, listener: RecordingPublishListener = RecordingPublishListener()): Throwable? =
        runCatching {
            RtmpServerSession(ByteArrayInputStream(bytes), ByteArrayOutputStream(), listener).run()
        }.exceptionOrNull()

    // --- chunk layer ---

    @Test
    fun `message declared larger than the limit is rejected before allocating it`() {
        val bytes = fmt0Header(6, RtmpChunkReader.MAX_MESSAGE_SIZE + 1)

        val error = runCatching { RtmpChunkReader(ByteArrayInputStream(bytes)).readMessage() }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("too large"))
    }

    @Test
    fun `declared message length is not allocated before its bytes arrive`() {
        val out = ByteArrayOutputStream()
        // Eight 8 MiB headers would be 64 MiB if allocated up front; only 1 KiB of data follows.
        for (chunkStreamId in 3..10) {
            out.write(fmt0Header(chunkStreamId, RtmpChunkReader.MAX_MESSAGE_SIZE))
            out.write(ByteArray(RtmpChunkReader.DEFAULT_CHUNK_SIZE))
        }
        out.write(fmt0Header(11, 1) + byteArrayOf(0x42))
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()), maxPendingBytes = 2048)

        assertEquals(0x42, reader.readMessage().payload.single().toInt())
    }

    @Test
    fun `unfinished data past the limit is rejected`() {
        val out = ByteArrayOutputStream()
        for (chunkStreamId in 3..10) {
            out.write(fmt0Header(chunkStreamId, 10_000))
            out.write(ByteArray(RtmpChunkReader.DEFAULT_CHUNK_SIZE))
        }
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()), maxPendingBytes = 1000)

        val error = runCatching { reader.readMessage() }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("unfinished"))
    }

    @Test
    fun `one large chunk is read without allocating its declared length at once`() {
        val size = 1_000_000
        val out = ByteArrayOutputStream()
        RtmpChunkWriter(out).apply { chunkSize = size }.write(6, RtmpMessageType.VIDEO, 1, 0, ByteArray(size) { 7 })
        // Data stops after 100 KB: memory held must stay near what arrived, under a limit far below 1 MB.
        val truncated = out.toByteArray().copyOf(100_000)
        val reader = RtmpChunkReader(ByteArrayInputStream(truncated), maxPendingBytes = 300_000)
        reader.chunkSize = size

        assertTrue(runCatching { reader.readMessage() }.exceptionOrNull() is java.io.EOFException)
    }

    @Test
    fun `large message before publish ends the session`() {
        val client = RtmpPublisherScript()
        client.command(3, 0, "connect", 1.0, mapOf("app" to "live"))
        client.media(RtmpMessageType.VIDEO, 0, ByteArray(RtmpChunkReader.PRE_PUBLISH_MAX_PENDING_BYTES.toInt() + 1))

        val error = runSession(client.bytes())

        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("unfinished"))
    }

    @Test
    fun `publisher may send messages larger than the pre-publish limit`() {
        val client = RtmpPublisherScript().connectAndPublish()
        val frame = avcKeyFrame() + ByteArray(RtmpChunkReader.PRE_PUBLISH_MAX_PENDING_BYTES.toInt())
        client.media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())
        client.media(RtmpMessageType.VIDEO, 33, frame)
        val listener = RecordingPublishListener()

        assertNull(runSession(client.bytes(), listener))
        assertEquals(2, listener.videoPackets.size)
    }

    @Test
    fun `finished messages free their share of the buffer limit`() {
        val out = ByteArrayOutputStream()
        val size = RtmpChunkReader.MAX_MESSAGE_SIZE
        val writer = RtmpChunkWriter(out)
        writer.chunkSize = size
        // Far more than MAX_PENDING_BYTES in total, but only one message is unfinished at a time.
        repeat(6) { writer.write(6, RtmpMessageType.VIDEO, 1, it * 33, ByteArray(size)) }
        val reader = RtmpChunkReader(ByteArrayInputStream(out.toByteArray()))
        reader.chunkSize = size

        repeat(6) { assertEquals(size, reader.readMessage().payload.size) }
    }

    /** Three unfinished messages, a small one, then a fourth unfinished message and another small one. */
    private fun nearLimitStream(): RtmpChunkReader {
        val chunk = RtmpChunkReader.DEFAULT_CHUNK_SIZE
        val out = ByteArrayOutputStream()
        for (chunkStreamId in 3..5) {
            out.write(fmt0Header(chunkStreamId, 10_000))
            out.write(ByteArray(chunk))
        }
        out.write(fmt0Header(9, 1) + byteArrayOf(0x42))
        out.write(fmt0Header(6, 10_000))
        out.write(ByteArray(chunk))
        out.write(fmt0Header(10, 1) + byteArrayOf(0x43))
        // Room for three unfinished chunks and the small messages, not for a fourth chunk.
        return RtmpChunkReader(ByteArrayInputStream(out.toByteArray()), maxPendingBytes = 4L * chunk - 1)
    }

    @Test
    fun `aborted messages free their share of the buffer limit`() {
        val reader = nearLimitStream()

        assertEquals(0x42, reader.readMessage().payload.single().toInt())
        reader.abort(3)
        assertEquals(0x43, reader.readMessage().payload.single().toInt())
    }

    @Test
    fun `without an abort the same stream exceeds the limit`() {
        val reader = nearLimitStream()

        assertEquals(0x42, reader.readMessage().payload.single().toInt())
        assertTrue(runCatching { reader.readMessage() }.exceptionOrNull() is IOException)
    }

    @Test
    fun `continuation chunk without a first chunk is rejected`() {
        val bytes = byteArrayOf(0xC6.toByte(), 1, 2, 3)

        val error = runCatching { RtmpChunkReader(ByteArrayInputStream(bytes)).readMessage() }.exceptionOrNull()

        assertTrue(error is IOException)
    }

    @Test
    fun `stream that ends inside a chunk raises EOF`() {
        val bytes = fmt0Header(6, 300) + ByteArray(50)

        val error = runCatching { RtmpChunkReader(ByteArrayInputStream(bytes)).readMessage() }.exceptionOrNull()

        assertTrue(error is java.io.EOFException)
    }

    // --- session layer ---

    @Test
    fun `chunk size of zero from the peer ends the session`() {
        val client = RtmpPublisherScript().connectAndPublish()
        client.control(RtmpMessageType.SET_CHUNK_SIZE, u32Payload(0))
        val listener = RecordingPublishListener()

        val error = runSession(client.bytes(), listener)

        assertTrue(error is IOException)
        assertEquals(listOf("start:live/stream", "stop"), listener.events)
    }

    @Test
    fun `truncated control message ends the session`() {
        val client = RtmpPublisherScript()
        client.control(RtmpMessageType.WINDOW_ACK_SIZE, byteArrayOf(0, 1))

        assertTrue(runSession(client.bytes()) is IOException)
    }

    @Test
    fun `wrong protocol version is refused at the handshake`() {
        val bytes = "GET / HTTP/1.1\r\n\r\n".toByteArray()

        val error = runSession(bytes)

        assertTrue(error is IOException)
        assertTrue(error!!.message!!.contains("Unsupported RTMP version"))
    }

    @Test
    fun `connection closed in the middle of the handshake ends the session quietly`() {
        val bytes = byteArrayOf(RtmpServerHandshake.RTMP_VERSION.toByte()) + ByteArray(100)
        val listener = RecordingPublishListener()

        assertNull(runSession(bytes, listener))
        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `garbage command payload does not hang the session`() {
        val client = RtmpPublisherScript()
        client.control(RtmpMessageType.SET_CHUNK_SIZE, u32Payload(4096))
        val out = ByteArrayOutputStream()
        RtmpChunkWriter(out).apply { chunkSize = 4096 }
            .write(3, RtmpMessageType.COMMAND_AMF0, 0, 0, byteArrayOf(0x02, 0x7F, 0x7F, 0x41))
        client.raw(out.toByteArray())

        // Either rejected or ignored; reaching here means the session returned.
        runSession(client.bytes())
    }

    @Test
    fun `playback request is refused`() {
        val client = RtmpPublisherScript()
        client.command(3, 0, "connect", 1.0, mapOf("app" to "live"))
        client.command(3, 0, "createStream", 2.0, null)
        client.command(8, 1, "play", 3.0, null, "stream")

        val error = runSession(client.bytes())

        assertTrue(error is IOException)
    }

    // --- broken media inside a valid session ---

    @Test
    fun `broken media tags are reported as unsupported and later frames still arrive`() {
        val client = RtmpPublisherScript().connectAndPublish()
        // AVC sequence header cut off after the profile bytes.
        client.media(RtmpMessageType.VIDEO, 0, avcSequenceHeader().copyOf(9))
        // Frame whose NAL length points past the end of the tag.
        client.media(RtmpMessageType.VIDEO, 10, byteArrayOf(0x17, 0x01, 0, 0, 0, 0, 0, 0x10, 0, 0x65))
        // AAC sequence header with an invalid sampling frequency index.
        client.media(RtmpMessageType.AUDIO, 0, byteArrayOf(0xAF.toByte(), 0x00, 0x17, 0x90.toByte()))
        client.media(RtmpMessageType.VIDEO, 20, avcSequenceHeader())
        client.media(RtmpMessageType.VIDEO, 33, avcKeyFrame())
        val listener = RecordingPublishListener()

        assertNull(runSession(client.bytes(), listener))

        val video = listener.videoPackets.map { it.first }
        assertTrue(video[0] is FlvVideoPacket.Unsupported)
        assertTrue(video[1] is FlvVideoPacket.Unsupported)
        assertTrue(video[2] is FlvVideoPacket.Config)
        assertTrue(video[3] is FlvVideoPacket.Frame)
        assertTrue(listener.audioPackets.single().first is FlvAudioPacket.Unsupported)
    }

    @Test
    fun `truncated HEVC configuration record is rejected`() {
        val error = runCatching {
            FlvTags.parseHevcDecoderConfigurationRecord(ByteArray(10) { 1 })
        }.exceptionOrNull()

        assertTrue(error is IOException)
    }

    @Test
    fun `enhanced RTMP tags that are too short are unsupported`() {
        // IsExHeader | key frame | CodedFrames, FourCC hvc1 cut off.
        val packet = FlvTags.parseVideo(byteArrayOf(0x91.toByte(), 'h'.code.toByte(), 'v'.code.toByte()))

        assertTrue(packet is FlvVideoPacket.Unsupported)
    }

    @Test
    fun `empty tags are unsupported`() {
        assertTrue(FlvTags.parseVideo(ByteArray(0)) is FlvVideoPacket.Unsupported)
        assertTrue(FlvTags.parseAudio(ByteArray(0)) is FlvAudioPacket.Unsupported)
        assertTrue(FlvTags.parseAudio(byteArrayOf(0xAF.toByte())) is FlvAudioPacket.Unsupported)
    }

    @Test
    fun `aggregate message with a tag size past the end is cut off safely`() {
        val client = RtmpPublisherScript().connectAndPublish()
        val good = flvTag(RtmpMessageType.AUDIO, 0, byteArrayOf(0xAF.toByte(), 0x01, 1))
        val broken = flvTag(RtmpMessageType.AUDIO, 23, byteArrayOf(0xAF.toByte(), 0x01, 2)).also {
            it[1] = 0x7F // size far larger than the payload
        }
        client.media(RtmpMessageType.AGGREGATE, 1000, good + broken)
        val listener = RecordingPublishListener()

        assertNull(runSession(client.bytes(), listener))

        assertEquals(listOf(1000L), listener.audioPackets.map { it.second })
    }
}
