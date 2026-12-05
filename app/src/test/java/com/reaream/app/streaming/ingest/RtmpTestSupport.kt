package com.reaream.app.streaming.ingest

import java.io.ByteArrayOutputStream
import java.util.Random

/** Builds what a publisher (camera) sends: C0, C1, C2 and chunked messages at chunk size 128. */
internal class RtmpPublisherScript(includeHandshake: Boolean = true) {
    private val out = ByteArrayOutputStream()
    private val writer = RtmpChunkWriter(out)

    init {
        if (includeHandshake) {
            out.write(RtmpServerHandshake.RTMP_VERSION)
            out.write(ByteArray(RtmpServerHandshake.PACKET_SIZE).also { Random(7).nextBytes(it); it.fill(0, 4, 8) })
            out.write(ByteArray(RtmpServerHandshake.PACKET_SIZE))
        }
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

    fun control(typeId: Int, payload: ByteArray) {
        writer.write(2, typeId, 0, 0, payload)
    }

    /** Raw bytes, e.g. a hand-built chunk header. */
    fun raw(bytes: ByteArray) {
        out.write(bytes)
    }

    /** connect, createStream and publish for rtmp://host/live/[streamName]. */
    fun connectAndPublish(streamName: String = "stream"): RtmpPublisherScript {
        command(3, 0, "connect", 1.0, mapOf("app" to "live", "type" to "nonprivate"))
        command(3, 0, "createStream", 2.0, null)
        command(8, 1, "publish", 3.0, null, streamName, "live")
        return this
    }

    fun bytes(): ByteArray = out.toByteArray()
}

internal fun avcSequenceHeader(spsTail: Byte = 0x28): ByteArray {
    val sps = byteArrayOf(0x67, 0x64, 0x00, spsTail)
    val pps = byteArrayOf(0x68, 0xEE.toByte())
    return byteArrayOf(0x17, 0x00, 0, 0, 0, 0x01, 0x64, 0x00, 0x28, 0xFF.toByte(), 0xE1.toByte(), 0, sps.size.toByte()) +
        sps + byteArrayOf(0x01, 0, pps.size.toByte()) + pps
}

internal fun avcKeyFrame(): ByteArray = byteArrayOf(0x17, 0x01, 0, 0, 0, 0, 0, 0, 2, 0x65, 0x01)

internal fun u32Payload(value: Long): ByteArray = byteArrayOf(
    (value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte(),
)

internal fun flvTag(type: Int, timestamp: Int, body: ByteArray): ByteArray {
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

/** Records publish events; thread-safe so it can be used with real sockets. */
internal class RecordingPublishListener : RtmpPublishListener {
    val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    val videoPackets: MutableList<Pair<FlvVideoPacket, Long>> = java.util.Collections.synchronizedList(mutableListOf())
    val audioPackets: MutableList<Pair<FlvAudioPacket, Long>> = java.util.Collections.synchronizedList(mutableListOf())
    @Volatile var metadata: StreamMetadata? = null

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
