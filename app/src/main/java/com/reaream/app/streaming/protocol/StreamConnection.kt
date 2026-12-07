package com.reaream.app.streaming.protocol

import com.reaream.app.data.model.VideoCodec

interface StreamConnection {
    suspend fun connect()
    suspend fun disconnect()
    fun sendVideo(data: ByteArray, timestampUs: Long, flags: Int = 0): Boolean
    fun sendAudio(data: ByteArray, timestampUs: Long, flags: Int = 0): Boolean
    val isConnected: Boolean

    fun updateVideoParameters(width: Int, height: Int, codec: VideoCodec) = Unit

    /** Null when send() writes to the network before returning, so the caller's own counts are accurate. */
    fun sendStats(): SendStats? = null
}

/** Counters of a connection that queues frames and writes them on its own thread. */
data class SendStats(
    /** Bytes written to the network since connecting. */
    val bytesSent: Long,
    /** Frames discarded since connecting because the queue was full. */
    val droppedFrames: Long,
    val queuedFrames: Int,
    val queueCapacity: Int,
)
