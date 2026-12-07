package com.reaream.app.streaming.ingest

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Receives events from a publishing RTMP client. Called on the session thread. */
interface RtmpPublishListener {
    fun onPublishStart(app: String, streamName: String) {}
    fun onMetadata(metadata: StreamMetadata) {}
    fun onVideo(packet: FlvVideoPacket, timestampMs: Long) {}
    fun onAudio(packet: FlvAudioPacket, timestampMs: Long) {}
    fun onPublishStop() {}
}

/**
 * Server side of one RTMP connection that accepts a single publisher
 * (connect -> releaseStream/FCPublish -> createStream -> publish) and forwards
 * the received audio/video/metadata to [listener].
 *
 * Playback (`play`) is not supported. The session is pure JVM code so it can be
 * driven by sockets on device and by in-memory streams in unit tests.
 */
class RtmpServerSession(
    input: InputStream,
    output: OutputStream,
    private val listener: RtmpPublishListener,
    private val log: (String) -> Unit = {},
    private val clockMillis: () -> Long = System::currentTimeMillis,
) {
    private val input = BufferedInputStream(input, 64 * 1024)
    private val output = BufferedOutputStream(output, 16 * 1024)
    private val reader = RtmpChunkReader(this.input, maxPendingBytes = RtmpChunkReader.PRE_PUBLISH_MAX_PENDING_BYTES)
    private val writer = RtmpChunkWriter(this.output)

    private var app: String = ""
    private var nextStreamId = 0
    private var publishing = false
    private var nalLengthSize = 4
    private var peerWindowAckSize = 0L
    private var lastAckedBytes = 0L
    private val startMillis = clockMillis()

    /** Runs the handshake and message loop until the peer disconnects. */
    fun run() {
        try {
            handshake()
            while (true) {
                val message = reader.readMessage()
                handleMessage(message)
                maybeSendAcknowledgement()
            }
        } catch (_: EOFException) {
            log("Publisher disconnected")
        } catch (e: java.net.SocketException) {
            log("Connection closed: ${e.message}")
        } finally {
            if (publishing) {
                publishing = false
                listener.onPublishStop()
            }
        }
    }

    private fun handshake() {
        val c0 = input.read()
        if (c0 < 0) throw EOFException("Connection closed before handshake")
        if (c0 != RtmpServerHandshake.RTMP_VERSION) {
            throw IOException("Unsupported RTMP version $c0 (RTMPE/RTMPT are not supported)")
        }
        val c1 = ByteArray(RtmpServerHandshake.PACKET_SIZE)
        readFully(c1)
        val response = RtmpServerHandshake.createResponse(c1, epochMillis = (clockMillis() - startMillis).toInt())
        output.write(response.bytes)
        output.flush()
        val c2 = ByteArray(RtmpServerHandshake.PACKET_SIZE)
        readFully(c2)
        log("Handshake completed (digest=${response.usedDigest})")
    }

    private fun handleMessage(message: RtmpMessage) {
        when (message.typeId) {
            RtmpMessageType.SET_CHUNK_SIZE -> {
                val size = (u32(message.payload, 0) and 0x7FFFFFFF).toInt()
                if (size < 1) throw IOException("Invalid peer chunk size $size")
                reader.chunkSize = size
                log("Peer chunk size: $size")
            }
            RtmpMessageType.ABORT -> reader.abort(u32(message.payload, 0).toInt())
            RtmpMessageType.WINDOW_ACK_SIZE -> peerWindowAckSize = u32(message.payload, 0)
            RtmpMessageType.USER_CONTROL -> handleUserControl(message.payload)
            RtmpMessageType.ACKNOWLEDGEMENT, RtmpMessageType.SET_PEER_BANDWIDTH -> Unit
            RtmpMessageType.COMMAND_AMF0 -> handleCommand(message, Amf0.decodeAll(message.payload))
            RtmpMessageType.COMMAND_AMF3 -> handleCommand(message, Amf0.decodeAll(message.payload, offset = 1))
            RtmpMessageType.DATA_AMF0 -> handleData(Amf0.decodeAll(message.payload))
            RtmpMessageType.DATA_AMF3 -> handleData(Amf0.decodeAll(message.payload, offset = 1))
            RtmpMessageType.AUDIO -> if (publishing) dispatchAudio(message.payload, message.timestamp)
            RtmpMessageType.VIDEO -> if (publishing) dispatchVideo(message.payload, message.timestamp)
            RtmpMessageType.AGGREGATE -> if (publishing) handleAggregate(message)
            else -> log("Ignoring RTMP message type ${message.typeId}")
        }
    }

    private fun handleUserControl(payload: ByteArray) {
        if (payload.size < 2) return
        val event = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
        if (event == USER_CONTROL_PING_REQUEST && payload.size >= 6) {
            val response = byteArrayOf(0, USER_CONTROL_PING_RESPONSE.toByte()) + payload.copyOfRange(2, 6)
            writer.write(CSID_CONTROL, RtmpMessageType.USER_CONTROL, 0, 0, response)
        }
    }

    private fun handleCommand(message: RtmpMessage, values: List<Any?>) {
        val name = values.getOrNull(0) as? String ?: return
        val transactionId = (values.getOrNull(1) as? Number)?.toDouble() ?: 0.0
        when (name) {
            "connect" -> {
                @Suppress("UNCHECKED_CAST")
                val commandObject = values.getOrNull(2) as? Map<String, Any?> ?: emptyMap()
                app = commandObject["app"] as? String ?: ""
                log("connect app=$app")
                writer.write(CSID_CONTROL, RtmpMessageType.WINDOW_ACK_SIZE, 0, 0, u32Bytes(SERVER_WINDOW_ACK_SIZE))
                writer.write(
                    CSID_CONTROL,
                    RtmpMessageType.SET_PEER_BANDWIDTH,
                    0,
                    0,
                    u32Bytes(SERVER_WINDOW_ACK_SIZE) + byteArrayOf(PEER_BANDWIDTH_DYNAMIC),
                )
                writer.write(CSID_CONTROL, RtmpMessageType.SET_CHUNK_SIZE, 0, 0, u32Bytes(SERVER_CHUNK_SIZE.toLong()))
                writer.chunkSize = SERVER_CHUNK_SIZE
                sendCommand(
                    CSID_COMMAND,
                    0,
                    "_result",
                    transactionId,
                    mapOf("fmsVer" to "FMS/3,0,1,123", "capabilities" to 31.0),
                    mapOf(
                        "level" to "status",
                        "code" to "NetConnection.Connect.Success",
                        "description" to "Connection succeeded.",
                        "objectEncoding" to 0.0,
                    ),
                )
            }
            "releaseStream", "FCPublish", "FCUnpublish", "getStreamLength", "_checkbw" -> {
                if (name == "FCUnpublish") stopPublishing()
                if (transactionId > 0) {
                    sendCommand(CSID_COMMAND, 0, "_result", transactionId, null, Amf0.Undefined)
                }
            }
            "createStream" -> {
                nextStreamId++
                sendCommand(CSID_COMMAND, 0, "_result", transactionId, null, nextStreamId.toDouble())
            }
            "publish" -> {
                val streamName = values.getOrNull(3) as? String ?: ""
                val streamId = message.messageStreamId
                writer.write(
                    CSID_CONTROL,
                    RtmpMessageType.USER_CONTROL,
                    0,
                    0,
                    byteArrayOf(0, USER_CONTROL_STREAM_BEGIN.toByte()) + u32Bytes(streamId.toLong()),
                )
                sendCommand(
                    CSID_STREAM,
                    streamId,
                    "onStatus",
                    0.0,
                    null,
                    mapOf(
                        "level" to "status",
                        "code" to "NetStream.Publish.Start",
                        "description" to "Start publishing",
                        "details" to streamName,
                    ),
                )
                log("publish app=$app stream=$streamName")
                publishing = true
                reader.maxPendingBytes = RtmpChunkReader.MAX_PENDING_BYTES
                nalLengthSize = 4
                listener.onPublishStart(app, streamName)
            }
            "deleteStream", "closeStream" -> stopPublishing()
            "play", "play2" -> {
                sendCommand(
                    CSID_STREAM,
                    message.messageStreamId,
                    "onStatus",
                    0.0,
                    null,
                    mapOf(
                        "level" to "error",
                        "code" to "NetStream.Play.Failed",
                        "description" to "This server only accepts publishers",
                    ),
                )
                throw IOException("Playback is not supported")
            }
            else -> {
                log("Unhandled command $name")
                if (transactionId > 0) {
                    sendCommand(
                        CSID_COMMAND,
                        0,
                        "_error",
                        transactionId,
                        null,
                        mapOf("level" to "error", "code" to "NetConnection.Call.Failed", "description" to name),
                    )
                }
            }
        }
    }

    private fun stopPublishing() {
        if (publishing) {
            publishing = false
            listener.onPublishStop()
        }
    }

    private fun handleData(values: List<Any?>) {
        val metadata = when (values.getOrNull(0)) {
            "@setDataFrame" -> if (values.getOrNull(1) == "onMetaData") values.getOrNull(2) else null
            "onMetaData" -> values.getOrNull(1)
            else -> null
        }
        if (metadata is Map<*, *>) {
            @Suppress("UNCHECKED_CAST")
            listener.onMetadata(StreamMetadata.fromAmf(metadata as Map<String, Any?>))
        }
    }

    private fun dispatchVideo(payload: ByteArray, timestampMs: Long) {
        val packet = try {
            FlvTags.parseVideo(payload, nalLengthSize)
        } catch (e: IOException) {
            FlvVideoPacket.Unsupported(e.message ?: "invalid video tag")
        }
        if (packet is FlvVideoPacket.Config) nalLengthSize = packet.nalLengthSize
        listener.onVideo(packet, timestampMs)
    }

    private fun dispatchAudio(payload: ByteArray, timestampMs: Long) {
        val packet = try {
            FlvTags.parseAudio(payload)
        } catch (e: IOException) {
            FlvAudioPacket.Unsupported(e.message ?: "invalid audio tag")
        }
        listener.onAudio(packet, timestampMs)
    }

    /** Aggregate message: a sequence of FLV tags (header + body + previous tag size). */
    private fun handleAggregate(message: RtmpMessage) {
        val data = message.payload
        var pos = 0
        var baseOffset: Long? = null
        while (pos + 11 <= data.size) {
            val tagType = data[pos].toInt() and 0x1F
            val size = ((data[pos + 1].toInt() and 0xFF) shl 16) or
                ((data[pos + 2].toInt() and 0xFF) shl 8) or
                (data[pos + 3].toInt() and 0xFF)
            val tagTimestamp = (((data[pos + 7].toLong() and 0xFF) shl 24) or
                ((data[pos + 4].toLong() and 0xFF) shl 16) or
                ((data[pos + 5].toLong() and 0xFF) shl 8) or
                (data[pos + 6].toLong() and 0xFF))
            val bodyStart = pos + 11
            val bodyEnd = bodyStart + size
            if (bodyEnd > data.size) break
            val offset = baseOffset ?: (message.timestamp - tagTimestamp).also { baseOffset = it }
            val timestamp = (tagTimestamp + offset) and 0xFFFFFFFFL
            val body = data.copyOfRange(bodyStart, bodyEnd)
            when (tagType) {
                RtmpMessageType.AUDIO -> dispatchAudio(body, timestamp)
                RtmpMessageType.VIDEO -> dispatchVideo(body, timestamp)
                RtmpMessageType.DATA_AMF0 -> handleData(Amf0.decodeAll(body))
            }
            pos = bodyEnd + 4
        }
    }

    private fun maybeSendAcknowledgement() {
        if (peerWindowAckSize <= 0) return
        val total = reader.bytesRead
        if (total - lastAckedBytes >= peerWindowAckSize) {
            lastAckedBytes = total
            writer.write(CSID_CONTROL, RtmpMessageType.ACKNOWLEDGEMENT, 0, 0, u32Bytes(total and 0xFFFFFFFFL))
        }
    }

    private fun sendCommand(chunkStreamId: Int, messageStreamId: Int, vararg values: Any?) {
        writer.write(chunkStreamId, RtmpMessageType.COMMAND_AMF0, messageStreamId, 0, Amf0.encode(*values))
    }

    private fun readFully(target: ByteArray) {
        var done = 0
        while (done < target.size) {
            val read = input.read(target, done, target.size - done)
            if (read < 0) throw EOFException("Connection closed during handshake")
            done += read
        }
    }

    private fun u32(data: ByteArray, pos: Int): Long {
        if (data.size < pos + 4) throw IOException("RTMP control message truncated")
        return ((data[pos].toLong() and 0xFF) shl 24) or
            ((data[pos + 1].toLong() and 0xFF) shl 16) or
            ((data[pos + 2].toLong() and 0xFF) shl 8) or
            (data[pos + 3].toLong() and 0xFF)
    }

    private fun u32Bytes(value: Long): ByteArray = byteArrayOf(
        (value shr 24).toByte(),
        (value shr 16).toByte(),
        (value shr 8).toByte(),
        value.toByte(),
    )

    companion object {
        private const val CSID_CONTROL = 2
        private const val CSID_COMMAND = 3
        private const val CSID_STREAM = 5
        private const val SERVER_CHUNK_SIZE = 4096
        private const val SERVER_WINDOW_ACK_SIZE = 2_500_000L
        private const val PEER_BANDWIDTH_DYNAMIC: Byte = 2
        private const val USER_CONTROL_STREAM_BEGIN = 0
        private const val USER_CONTROL_PING_REQUEST = 6
        private const val USER_CONTROL_PING_RESPONSE = 7
    }
}
