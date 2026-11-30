package com.reaream.app.streaming.ingest

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Random

class RtmpServerSessionTest {

    private class RecordingListener : RtmpPublishListener {
        val events = mutableListOf<String>()
        val videoPackets = mutableListOf<Pair<FlvVideoPacket, Long>>()
        val audioPackets = mutableListOf<Pair<FlvAudioPacket, Long>>()
        var metadata: StreamMetadata? = null

        override fun onPublishStart(app: String, streamName: String) {
            events += "start:$app/$streamName"
        }

        override fun onMetadata(metadata: StreamMetadata) {
            this.metadata = metadata
            events += "metadata"
        }

        override fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {
            videoPackets += packet to timestampMs
        }

        override fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {
            audioPackets += packet to timestampMs
        }

        override fun onPublishStop() {
            events += "stop"
        }
    }

    @Test
    fun `publisher session delivers metadata, video and audio then stops on disconnect`() {
        val client = ClientScript()
        client.command(3, 0, "connect", 1.0, mapOf("app" to "live", "type" to "nonprivate"))
        client.command(3, 0, "releaseStream", 2.0, null, "osmo")
        client.command(3, 0, "FCPublish", 3.0, null, "osmo")
        client.command(3, 0, "createStream", 4.0, null)
        client.command(8, 1, "publish", 5.0, null, "osmo", "live")
        client.data(
            "@setDataFrame",
            "onMetaData",
            mapOf("width" to 1920.0, "height" to 1080.0, "videocodecid" to 7.0, "audiocodecid" to 10.0),
        )
        client.media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())
        client.media(RtmpMessageType.AUDIO, 0, byteArrayOf(0xAF.toByte(), 0x00, 0x12, 0x10))
        client.media(RtmpMessageType.VIDEO, 33, byteArrayOf(0x17, 0x01, 0, 0, 0, 0, 0, 0, 2, 0x65, 0x01))
        client.media(RtmpMessageType.AUDIO, 23, byteArrayOf(0xAF.toByte(), 0x01, 0x21, 0x10))

        val listener = RecordingListener()
        val serverOutput = ByteArrayOutputStream()
        RtmpServerSession(ByteArrayInputStream(client.bytes()), serverOutput, listener).run()

        assertEquals(listOf("start:live/osmo", "metadata", "stop"), listener.events)
        assertEquals(1920, listener.metadata?.width)

        assertEquals(2, listener.videoPackets.size)
        assertTrue(listener.videoPackets[0].first is FlvVideoPacket.Config)
        val frame = listener.videoPackets[1].first as FlvVideoPacket.Frame
        assertEquals(33L, listener.videoPackets[1].second)
        assertTrue(frame.isKeyFrame)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x01), frame.annexB)

        assertEquals(2, listener.audioPackets.size)
        assertTrue(listener.audioPackets[0].first is FlvAudioPacket.AacConfig)
        assertEquals(23L, listener.audioPackets[1].second)

        val replies = parseServerReplies(serverOutput.toByteArray())
        val commands = replies.filter { it.typeId == RtmpMessageType.COMMAND_AMF0 }.map { Amf0.decodeAll(it.payload) }
        val connectResult = commands.first { it[0] == "_result" && it[1] == 1.0 }
        @Suppress("UNCHECKED_CAST")
        assertEquals("NetConnection.Connect.Success", (connectResult[3] as Map<String, Any?>)["code"])
        val createStreamResult = commands.first { it[0] == "_result" && it[1] == 4.0 }
        assertEquals(1.0, createStreamResult[3])
        val onStatus = commands.first { it[0] == "onStatus" }
        @Suppress("UNCHECKED_CAST")
        assertEquals("NetStream.Publish.Start", (onStatus[3] as Map<String, Any?>)["code"])
        assertTrue(replies.any { it.typeId == RtmpMessageType.USER_CONTROL && it.payload[1].toInt() == 0 })
    }

    @Test
    fun `media before publish is ignored`() {
        val client = ClientScript()
        client.command(3, 0, "connect", 1.0, mapOf("app" to "live"))
        client.media(RtmpMessageType.VIDEO, 0, avcSequenceHeader())

        val listener = RecordingListener()
        RtmpServerSession(ByteArrayInputStream(client.bytes()), ByteArrayOutputStream(), listener).run()

        assertTrue(listener.videoPackets.isEmpty())
        assertTrue(listener.events.isEmpty())
    }

    @Test
    fun `aggregate messages are split into tags with rebased timestamps`() {
        val client = ClientScript()
        client.command(3, 0, "connect", 1.0, mapOf("app" to "live"))
        client.command(3, 0, "createStream", 2.0, null)
        client.command(8, 1, "publish", 3.0, null, "osmo", "live")
        val tag1 = flvTag(RtmpMessageType.AUDIO, 100, byteArrayOf(0xAF.toByte(), 0x01, 1))
        val tag2 = flvTag(RtmpMessageType.AUDIO, 123, byteArrayOf(0xAF.toByte(), 0x01, 2))
        client.media(RtmpMessageType.AGGREGATE, 5000, tag1 + tag2)

        val listener = RecordingListener()
        RtmpServerSession(ByteArrayInputStream(client.bytes()), ByteArrayOutputStream(), listener).run()

        assertEquals(listOf(5000L, 5023L), listener.audioPackets.map { it.second })
    }

    /** Builds what a publisher (camera) sends: C0, C1, C2 and chunked messages at chunk size 128. */
    private class ClientScript {
        private val out = ByteArrayOutputStream()
        private val writer = RtmpChunkWriter(out)

        init {
            out.write(RtmpServerHandshake.RTMP_VERSION)
            out.write(ByteArray(RtmpServerHandshake.PACKET_SIZE).also { Random(7).nextBytes(it); it.fill(0, 4, 8) })
            out.write(ByteArray(RtmpServerHandshake.PACKET_SIZE))
        }

        fun command(chunkStreamId: Int, messageStreamId: Int, vararg values: Any?) {
            writer.write(chunkStreamId, RtmpMessageType.COMMAND_AMF0, messageStreamId, 0, Amf0.encode(*values))
        }

        fun data(vararg values: Any?) {
            writer.write(4, RtmpMessageType.DATA_AMF0, 1, 0, Amf0.encode(*values))
        }

        fun media(typeId: Int, timestamp: Int, payload: ByteArray) {
            writer.write(if (typeId == RtmpMessageType.AUDIO) 4 else 6, typeId, 1, timestamp, payload)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun parseServerReplies(bytes: ByteArray): List<RtmpMessage> {
        val handshakeSize = 1 + 2 * RtmpServerHandshake.PACKET_SIZE
        val input = ByteArrayInputStream(bytes, handshakeSize, bytes.size - handshakeSize)
        val reader = RtmpChunkReader(input)
        val messages = mutableListOf<RtmpMessage>()
        while (input.available() > 0) {
            val message = reader.readMessage()
            if (message.typeId == RtmpMessageType.SET_CHUNK_SIZE) {
                val payload = message.payload
                reader.chunkSize = ((payload[0].toInt() and 0x7F) shl 24) or
                    ((payload[1].toInt() and 0xFF) shl 16) or
                    ((payload[2].toInt() and 0xFF) shl 8) or
                    (payload[3].toInt() and 0xFF)
            }
            messages += message
        }
        return messages
    }

    private fun avcSequenceHeader(): ByteArray {
        val sps = byteArrayOf(0x67, 0x64, 0x00, 0x28)
        val pps = byteArrayOf(0x68, 0xEE.toByte())
        return byteArrayOf(0x17, 0x00, 0, 0, 0, 0x01, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte()) +
            sps + byteArrayOf(0x01, 0, pps.size.toByte()) + pps
    }

    private fun flvTag(type: Int, timestamp: Int, body: ByteArray): ByteArray {
        val header = byteArrayOf(
            type.toByte(),
            (body.size shr 16).toByte(), (body.size shr 8).toByte(), body.size.toByte(),
            (timestamp shr 16).toByte(), (timestamp shr 8).toByte(), timestamp.toByte(), (timestamp shr 24).toByte(),
            0, 0, 0,
        )
        val tagSize = header.size + body.size
        return header + body + byteArrayOf(
            (tagSize shr 24).toByte(), (tagSize shr 16).toByte(), (tagSize shr 8).toByte(), tagSize.toByte(),
        )
    }
}
