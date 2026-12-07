package com.reaream.app.streaming.ingest

import com.reaream.app.streaming.protocol.RtmpChunkHeader
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A fully reassembled RTMP message. */
class RtmpMessage(
    val chunkStreamId: Int,
    val typeId: Int,
    val messageStreamId: Int,
    /** Message timestamp in milliseconds (32-bit, wraps). */
    val timestamp: Long,
    val payload: ByteArray,
)

object RtmpMessageType {
    const val SET_CHUNK_SIZE = 1
    const val ABORT = 2
    const val ACKNOWLEDGEMENT = 3
    const val USER_CONTROL = 4
    const val WINDOW_ACK_SIZE = 5
    const val SET_PEER_BANDWIDTH = 6
    const val AUDIO = 8
    const val VIDEO = 9
    const val DATA_AMF3 = 15
    const val COMMAND_AMF3 = 17
    const val DATA_AMF0 = 18
    const val COMMAND_AMF0 = 20
    const val AGGREGATE = 22
}

/**
 * Reassembles RTMP chunks (all four header formats, 1-3 byte basic headers and
 * extended timestamps) into [RtmpMessage]s.
 */
class RtmpChunkReader(
    private val input: InputStream,
    /** Cap on bytes held for messages still being reassembled, across all chunk streams. */
    var maxPendingBytes: Long = MAX_PENDING_BYTES,
) {

    private class ChunkStreamState {
        var timestamp: Long = 0
        var timestampDelta: Long = 0
        var length: Int = 0
        var typeId: Int = 0
        var messageStreamId: Int = 0
        var hasExtendedTimestamp: Boolean = false
        var buffer: ByteArray? = null
        var filled: Int = 0
    }

    private val states = HashMap<Int, ChunkStreamState>()

    /** Bytes allocated for messages that are still being reassembled, across all chunk streams. */
    private var pendingBytes = 0L

    /** Incoming chunk size, updated when the peer sends Set Chunk Size. */
    var chunkSize: Int = DEFAULT_CHUNK_SIZE
        set(value) {
            require(value in 1..MAX_CHUNK_SIZE) { "Invalid chunk size: $value" }
            field = value
        }

    /** Total bytes consumed from the stream (for acknowledgements). */
    var bytesRead: Long = 0
        private set

    /** Drops a partially received message (Abort message). */
    fun abort(chunkStreamId: Int) {
        states[chunkStreamId]?.let { dropBuffer(it) }
    }

    /**
     * Reads chunks until one message is complete.
     * @throws EOFException when the peer closes the connection.
     */
    fun readMessage(): RtmpMessage {
        while (true) {
            val first = u8()
            val fmt = first ushr 6
            val chunkStreamId = when (val low = first and 0x3F) {
                0 -> 64 + u8()
                1 -> {
                    val b1 = u8()
                    val b2 = u8()
                    64 + b1 + (b2 shl 8)
                }
                else -> low
            }

            val existing = states[chunkStreamId]
            if (existing == null && fmt != 0) {
                throw IOException("Chunk stream $chunkStreamId started with fmt $fmt")
            }
            val state = existing ?: ChunkStreamState().also { states[chunkStreamId] = it }
            var startsMessage = state.filled == 0
            if (fmt != 3 && !startsMessage) {
                // A new header arrived mid-message: the peer abandoned the previous message.
                dropBuffer(state)
                startsMessage = true
            }

            when (fmt) {
                0 -> {
                    var ts = u24().toLong()
                    state.length = u24()
                    state.typeId = u8()
                    state.messageStreamId = u32le()
                    state.hasExtendedTimestamp = ts == EXTENDED_TIMESTAMP_MARKER
                    if (state.hasExtendedTimestamp) ts = u32()
                    state.timestamp = ts
                    state.timestampDelta = 0
                }
                1, 2 -> {
                    var delta = u24().toLong()
                    if (fmt == 1) {
                        state.length = u24()
                        state.typeId = u8()
                    }
                    state.hasExtendedTimestamp = delta == EXTENDED_TIMESTAMP_MARKER
                    if (state.hasExtendedTimestamp) delta = u32()
                    state.timestampDelta = delta
                    state.timestamp = (state.timestamp + delta) and 0xFFFFFFFFL
                }
                else -> {
                    if (state.hasExtendedTimestamp) {
                        // Extended timestamp is repeated on type 3 chunks; the value is the same
                        // as the one already applied, so it is read and ignored.
                        u32()
                    }
                    if (startsMessage) {
                        state.timestamp = (state.timestamp + state.timestampDelta) and 0xFFFFFFFFL
                    }
                }
            }

            if (state.length > MAX_MESSAGE_SIZE) {
                throw IOException("RTMP message too large: ${state.length}")
            }
            if (startsMessage) {
                dropBuffer(state)
                state.buffer = EMPTY
            }

            var remaining = minOf(chunkSize, state.length - state.filled)
            while (remaining > 0) {
                // Read in steps so memory follows the bytes received, not the length the peer declared.
                val step = minOf(remaining, READ_STEP)
                val buffer = ensureCapacity(state, state.filled + step)
                readFully(buffer, state.filled, step)
                state.filled += step
                remaining -= step
            }

            if (state.filled >= state.length) {
                val buffer = state.buffer ?: EMPTY
                dropBuffer(state)
                return RtmpMessage(
                    chunkStreamId = chunkStreamId,
                    typeId = state.typeId,
                    messageStreamId = state.messageStreamId,
                    timestamp = state.timestamp,
                    payload = buffer,
                )
            }
        }
    }

    /** Grows the message buffer to hold [needed] bytes; it never exceeds the message length. */
    private fun ensureCapacity(state: ChunkStreamState, needed: Int): ByteArray {
        val current = state.buffer ?: EMPTY
        if (current.size >= needed) return current
        val newSize = minOf(state.length, maxOf(needed, current.size * 2))
        val added = newSize - current.size
        if (pendingBytes + added > maxPendingBytes) {
            throw IOException("Too much unfinished RTMP data (${pendingBytes + added} bytes)")
        }
        val grown = current.copyOf(newSize)
        state.buffer = grown
        pendingBytes += added
        return grown
    }

    private fun dropBuffer(state: ChunkStreamState) {
        state.buffer?.let { pendingBytes -= it.size }
        state.buffer = null
        state.filled = 0
    }

    private fun readFully(target: ByteArray, offset: Int, length: Int) {
        var done = 0
        while (done < length) {
            val read = input.read(target, offset + done, length - done)
            if (read < 0) throw EOFException("RTMP peer closed the connection")
            done += read
        }
        bytesRead += length
    }

    private fun u8(): Int {
        val value = input.read()
        if (value < 0) throw EOFException("RTMP peer closed the connection")
        bytesRead++
        return value
    }

    private fun u24(): Int = (u8() shl 16) or (u8() shl 8) or u8()

    private fun u32(): Long =
        (u8().toLong() shl 24) or (u8().toLong() shl 16) or (u8().toLong() shl 8) or u8().toLong()

    private fun u32le(): Int = u8() or (u8() shl 8) or (u8() shl 16) or (u8() shl 24)

    companion object {
        const val DEFAULT_CHUNK_SIZE = 128
        const val MAX_CHUNK_SIZE = 0x7FFFFFFF
        /** Larger than any source key frame we expect; the decoder input buffer is 4 MiB. */
        const val MAX_MESSAGE_SIZE = 8 * 1024 * 1024
        const val MAX_PENDING_BYTES = 32L * 1024 * 1024
        /** Before publish only small commands are expected, so a connection may hold little. */
        const val PRE_PUBLISH_MAX_PENDING_BYTES = 256L * 1024
        private const val READ_STEP = 64 * 1024
        private val EMPTY = ByteArray(0)
        private const val EXTENDED_TIMESTAMP_MARKER = 0xFFFFFFL
    }
}

/** Serialises RTMP messages into chunks (fmt 0 header + fmt 3 continuations). */
class RtmpChunkWriter(private val output: OutputStream) {

    var chunkSize: Int = RtmpChunkReader.DEFAULT_CHUNK_SIZE

    @Synchronized
    fun write(
        chunkStreamId: Int,
        typeId: Int,
        messageStreamId: Int,
        timestamp: Int,
        payload: ByteArray,
    ) {
        require(chunkStreamId in 2..63) { "Only single-byte chunk stream ids are supported" }
        val extended = (timestamp.toLong() and 0xFFFFFFFFL) >= 0xFFFFFF
        val header = RtmpChunkHeader.create(
            chunkStreamId = chunkStreamId,
            timestamp = if (extended) 0xFFFFFF else timestamp,
            messageLength = payload.size,
            messageTypeId = typeId,
            messageStreamId = messageStreamId,
        )
        output.write(header)
        if (extended) writeU32(timestamp)

        var offset = 0
        while (true) {
            val length = minOf(chunkSize, payload.size - offset)
            output.write(payload, offset, length)
            offset += length
            if (offset >= payload.size) break
            output.write(0xC0 or chunkStreamId)
            if (extended) writeU32(timestamp)
        }
        output.flush()
    }

    private fun writeU32(value: Int) {
        output.write((value ushr 24) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write(value and 0xFF)
    }
}
