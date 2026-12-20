package com.reaream.app.streaming.ingest

/**
 * Converts decoded PCM (16-bit little endian, interleaved, any rate/channel count)
 * to 44.1 kHz PCM with [targetChannels] channels (1 or 2) for the AAC encoder path.
 *
 * Channel mapping: mono input is copied to both channels; for stereo output the first
 * two input channels are kept as left/right; for mono output all channels are averaged.
 * Uses linear interpolation; state is kept between calls so consecutive buffers join
 * without clicks.
 */
class PcmResampler(
    private val targetSampleRate: Int = 44_100,
    val targetChannels: Int = 2,
) {
    init {
        require(targetChannels == 1 || targetChannels == 2) { "Unsupported channel count $targetChannels" }
    }

    private var sourceRate = 0
    private var sourceChannels = 0
    private var position = 0.0
    private val previous = IntArray(targetChannels)
    private var hasPrevious = false

    fun reset() {
        sourceRate = 0
        sourceChannels = 0
        position = 0.0
        previous.fill(0)
        hasPrevious = false
    }

    fun convert(pcm: ByteArray, size: Int, sampleRate: Int, channelCount: Int): ByteArray {
        require(sampleRate > 0 && channelCount > 0) { "Invalid PCM format ${sampleRate}Hz/$channelCount" }
        if (sampleRate != sourceRate || channelCount != sourceChannels) {
            reset()
            sourceRate = sampleRate
            sourceChannels = channelCount
        }
        val frameBytes = 2 * channelCount
        val frames = size / frameBytes
        if (frames == 0) return ByteArray(0)

        // tracks[c][i]: output channel c of input frame i.
        val tracks = Array(targetChannels) { IntArray(frames) }
        for (frame in 0 until frames) {
            val base = frame * frameBytes
            if (targetChannels == 1) {
                var sum = 0
                for (channel in 0 until channelCount) sum += sampleAt(pcm, base + channel * 2)
                tracks[0][frame] = sum / channelCount
            } else {
                val left = sampleAt(pcm, base)
                tracks[0][frame] = left
                tracks[1][frame] = if (channelCount == 1) left else sampleAt(pcm, base + 2)
            }
        }

        if (!hasPrevious) {
            for (c in 0 until targetChannels) previous[c] = tracks[c][0]
            hasPrevious = true
            position = 1.0
        }

        // Virtual sequence per channel: index 0 = previous, index i (1..frames) = track[i - 1].
        val step = sampleRate.toDouble() / targetSampleRate
        val outFrameBytes = 2 * targetChannels
        val estimated = ((frames + 1 - position) / step).toInt() + 2
        val out = ByteArray(estimated.coerceAtLeast(0) * outFrameBytes)
        var outFrames = 0
        while (position < frames && (outFrames + 1) * outFrameBytes <= out.size) {
            val index = position.toInt()
            val fraction = position - index
            for (c in 0 until targetChannels) {
                val a = if (index == 0) previous[c] else tracks[c][index - 1]
                val b = tracks[c][index]
                val value = (a + (b - a) * fraction).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                val at = outFrames * outFrameBytes + c * 2
                out[at] = (value and 0xFF).toByte()
                out[at + 1] = ((value shr 8) and 0xFF).toByte()
            }
            outFrames++
            position += step
        }
        position -= frames
        for (c in 0 until targetChannels) previous[c] = tracks[c][frames - 1]
        val outBytes = outFrames * outFrameBytes
        return if (outBytes == out.size) out else out.copyOf(outBytes)
    }

    private fun sampleAt(pcm: ByteArray, index: Int): Int =
        ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xFF)).toShort().toInt()
}

/**
 * Maps stream presentation timestamps to local render times so frames that arrive
 * in bursts over Wi-Fi are released at a steady pace. Frames that come out late are
 * rendered at once, so the backlog after a stall is caught up instead of delaying the
 * stream. Re-anchors when the stream's timeline moves (publisher restart, timestamp
 * wrap, timestamps that stood still during a stall).
 */
class PlayoutClock(
    private val latencyNs: Long = 80_000_000L,
    private val resyncThresholdNs: Long = 500_000_000L,
) {
    private var basePtsUs = Long.MIN_VALUE
    private var baseRenderNs = 0L

    /** Smallest lateness since frames started coming out more than the threshold late, and when it was seen. */
    private var leastLateNs = Long.MAX_VALUE
    private var leastLateAtNs = 0L

    fun reset() {
        basePtsUs = Long.MIN_VALUE
        leastLateNs = Long.MAX_VALUE
    }

    fun renderTimeNs(ptsUs: Long, nowNs: Long): Long {
        if (basePtsUs == Long.MIN_VALUE) anchor(ptsUs, nowNs)
        val target = baseRenderNs + (ptsUs - basePtsUs) * 1_000L
        val lateNs = nowNs - target
        if (lateNs > resyncThresholdNs) {
            if (lateNs < leastLateNs) {
                leastLateNs = lateNs
                leastLateAtNs = nowNs
                return nowNs
            }
            // Lateness that has stopped shrinking is not a backlog being caught up: the timeline moved.
            if (nowNs - leastLateAtNs < resyncThresholdNs) return nowNs
            anchor(ptsUs, nowNs)
            return baseRenderNs
        }
        leastLateNs = Long.MAX_VALUE
        if (target > nowNs + latencyNs + resyncThresholdNs) {
            anchor(ptsUs, nowNs)
            return baseRenderNs
        }
        return maxOf(target, nowNs)
    }

    private fun anchor(ptsUs: Long, nowNs: Long) {
        basePtsUs = ptsUs
        baseRenderNs = nowNs + latencyNs
        leastLateNs = Long.MAX_VALUE
    }
}

object IngestAddresses {

    const val DEFAULT_APP = "live"
    /** Only shown in the receive URL; the server accepts any app and stream key. */
    const val DEFAULT_STREAM_KEY = "stream"
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    const val DEFAULT_PORT = 1935

    private val HOTSPOT_PREFIXES = listOf("ap", "swlan", "softap", "wlan1", "wigig")
    private val EXCLUDED_PREFIXES = listOf("rmnet", "ccmni", "v4-", "dummy", "tun", "lo", "p2p-dev", "ip6tnl", "clat")

    /** One IPv4 address of a network interface; [isWifiClient] when it is the phone's own Wi-Fi connection. */
    data class InterfaceAddress(val interfaceName: String, val address: String, val isWifiClient: Boolean = false)

    /**
     * Picks addresses the RTMP source can reach, best first: tethering hotspot interfaces,
     * then Wi-Fi/Ethernet. Mobile data, loopback and link-local addresses are dropped.
     */
    fun rankReceiveAddresses(addresses: List<InterfaceAddress>): List<String> {
        // With Wi-Fi connected, the hotspot is another wlan interface (wlan2 on a Pixel).
        val wifiClientKnown = addresses.any { it.isWifiClient }
        return addresses
            .filter { isUsableIpv4(it.address) }
            .filterNot { candidate -> EXCLUDED_PREFIXES.any { candidate.interfaceName.startsWith(it) } }
            .sortedBy { candidate ->
                when {
                    HOTSPOT_PREFIXES.any { candidate.interfaceName.startsWith(it) } -> 0
                    candidate.interfaceName.startsWith("wlan") && wifiClientKnown && !candidate.isWifiClient -> 0
                    candidate.interfaceName.startsWith("wlan") -> 1
                    candidate.interfaceName.startsWith("eth") -> 2
                    else -> 3
                }
            }
            .map { it.address }
            .distinct()
    }

    fun buildUrl(host: String, port: Int, streamKey: String = DEFAULT_STREAM_KEY): String {
        return "rtmp://$host:$port/$DEFAULT_APP/$streamKey"
    }

    fun clampPort(port: Int): Int = port.coerceIn(MIN_PORT, MAX_PORT)

    private fun isUsableIpv4(address: String): Boolean {
        val parts = address.split('.')
        if (parts.size != 4) return false
        val octets = parts.map { it.toIntOrNull() ?: return false }
        if (octets.any { it !in 0..255 }) return false
        if (octets[0] == 127 || octets[0] == 0) return false
        if (octets[0] == 169 && octets[1] == 254) return false
        return true
    }
}

/** Encoder orientation for an external source: portrait sources get a portrait encoder. */
internal fun encoderOrientationForSource(width: Int, height: Int): Int =
    if (width > 0 && height > width) 90 else 0

/**
 * Keeps RTMP-received audio aligned with the wall clock so the outgoing stream never
 * runs out of audio (source disconnected, Wi-Fi stall) and never drifts far ahead
 * (publisher clock slightly fast, bursts after a stall).
 */
class ExternalAudioPacer(
    private val sampleRate: Int = 44_100,
    // A Wi-Fi camera's audio can pause for several hundred ms and then arrive in a burst; filling sooner cuts a hole in it.
    private val maxLagNs: Long = 1_000_000_000L,
    private val targetLagNs: Long = 100_000_000L,
    private val maxLeadNs: Long = 500_000_000L,
    private val targetLeadNs: Long = 100_000_000L,
) {
    /** Number of silent frames to insert so the stream stays at most [maxLagNs] behind real time. */
    fun silenceFramesNeeded(elapsedNs: Long, framesCaptured: Long): Long {
        val lagNs = elapsedNs - framesToNs(framesCaptured)
        if (lagNs <= maxLagNs) return 0L
        return nsToFrames(lagNs - targetLagNs).coerceAtLeast(0L)
    }

    /** Frames of [frames] to drop: all past [maxLeadNs] ahead, a small share past [targetLeadNs]. */
    fun framesToDrop(elapsedNs: Long, framesCaptured: Long, frames: Int): Int {
        val leadNs = framesToNs(framesCaptured) - elapsedNs
        if (leadNs > maxLeadNs) return frames
        if (leadNs <= targetLeadNs) return 0
        return minOf(nsToFrames(leadNs - targetLeadNs), (frames / CATCH_UP_DIVISOR).toLong()).toInt()
    }

    private fun framesToNs(frames: Long): Long = frames * 1_000_000_000L / sampleRate

    private fun nsToFrames(ns: Long): Long = ns * sampleRate / 1_000_000_000L

    private companion object {
        /** Dropping 1 frame in 20 plays 5% fast: a lead of 400 ms is gone in about 8 s, with the pitch raised by under a semitone meanwhile. */
        const val CATCH_UP_DIVISOR = 20
    }
}

/** Removes [drop] of the [frames] frames, spread evenly so no audible gap is cut out. */
internal fun dropFramesEvenly(pcm: ByteArray, frames: Int, bytesPerFrame: Int, drop: Int): ByteArray {
    val out = ByteArray((frames - drop) * bytesPerFrame)
    var at = 0
    for (i in 0 until frames) {
        if ((i + 1L) * drop / frames != i.toLong() * drop / frames) continue
        System.arraycopy(pcm, i * bytesPerFrame, out, at, bytesPerFrame)
        at += bytesPerFrame
    }
    return out
}
