package com.reaream.app.streaming.ingest

/**
 * Converts decoded PCM (16-bit little endian, interleaved, any rate/channel count)
 * to the 44.1 kHz mono PCM that the existing AAC encoder path expects.
 * Uses channel averaging and linear interpolation; state is kept between calls so
 * consecutive buffers join without clicks.
 */
class PcmMonoResampler(private val targetSampleRate: Int = 44_100) {

    private var sourceRate = 0
    private var sourceChannels = 0
    private var position = 0.0
    private var previousSample = 0
    private var hasPrevious = false

    fun reset() {
        sourceRate = 0
        sourceChannels = 0
        position = 0.0
        previousSample = 0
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

        val mono = IntArray(frames)
        for (frame in 0 until frames) {
            var sum = 0
            val base = frame * frameBytes
            for (channel in 0 until channelCount) {
                val index = base + channel * 2
                sum += ((pcm[index + 1].toInt() shl 8) or (pcm[index].toInt() and 0xFF)).toShort().toInt()
            }
            mono[frame] = sum / channelCount
        }

        if (!hasPrevious) {
            previousSample = mono[0]
            hasPrevious = true
            position = 1.0
        }

        // Virtual sequence: index 0 = previousSample, index i (1..frames) = mono[i - 1].
        val step = sampleRate.toDouble() / targetSampleRate
        val estimated = ((frames + 1 - position) / step).toInt() + 2
        val out = ByteArray(estimated.coerceAtLeast(0) * 2)
        var outSamples = 0
        while (position < frames && outSamples * 2 + 1 < out.size) {
            val index = position.toInt()
            val fraction = position - index
            val a = if (index == 0) previousSample else mono[index - 1]
            val b = mono[index]
            val value = (a + (b - a) * fraction).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[outSamples * 2] = (value and 0xFF).toByte()
            out[outSamples * 2 + 1] = ((value shr 8) and 0xFF).toByte()
            outSamples++
            position += step
        }
        position -= frames
        previousSample = mono[frames - 1]
        return if (outSamples * 2 == out.size) out else out.copyOf(outSamples * 2)
    }
}

/**
 * Maps stream presentation timestamps to local render times so frames that arrive
 * in bursts over Wi-Fi are released at a steady pace. Falls back to "render now"
 * and re-anchors when the stream jumps (publisher restart, timestamp wrap, stalls).
 */
class PlayoutClock(
    private val latencyNs: Long = 80_000_000L,
    private val resyncThresholdNs: Long = 500_000_000L,
) {
    private var basePtsUs = Long.MIN_VALUE
    private var baseRenderNs = 0L

    fun reset() {
        basePtsUs = Long.MIN_VALUE
    }

    fun renderTimeNs(ptsUs: Long, nowNs: Long): Long {
        if (basePtsUs == Long.MIN_VALUE) anchor(ptsUs, nowNs)
        var target = baseRenderNs + (ptsUs - basePtsUs) * 1_000L
        if (target < nowNs - resyncThresholdNs || target > nowNs + latencyNs + resyncThresholdNs) {
            anchor(ptsUs, nowNs)
            target = baseRenderNs
        }
        return maxOf(target, nowNs)
    }

    private fun anchor(ptsUs: Long, nowNs: Long) {
        basePtsUs = ptsUs
        baseRenderNs = nowNs + latencyNs
    }
}

object IngestAddresses {

    const val DEFAULT_APP = "live"
    const val DEFAULT_STREAM_KEY = "osmo"
    const val MIN_PORT = 1024
    const val MAX_PORT = 65535
    const val DEFAULT_PORT = 1935

    private val HOTSPOT_PREFIXES = listOf("ap", "swlan", "softap", "wlan1", "wigig")
    private val EXCLUDED_PREFIXES = listOf("rmnet", "ccmni", "v4-", "dummy", "tun", "lo", "p2p-dev", "ip6tnl", "clat")

    /** One IPv4 address of a network interface. */
    data class InterfaceAddress(val interfaceName: String, val address: String)

    /**
     * Picks addresses the camera can reach, best first: tethering hotspot interfaces,
     * then Wi-Fi/Ethernet. Mobile data, loopback and link-local addresses are dropped.
     */
    fun rankReceiveAddresses(addresses: List<InterfaceAddress>): List<String> =
        addresses
            .filter { isUsableIpv4(it.address) }
            .filterNot { candidate -> EXCLUDED_PREFIXES.any { candidate.interfaceName.startsWith(it) } }
            .sortedBy { candidate ->
                when {
                    HOTSPOT_PREFIXES.any { candidate.interfaceName.startsWith(it) } -> 0
                    candidate.interfaceName.startsWith("wlan") -> 1
                    candidate.interfaceName.startsWith("eth") -> 2
                    else -> 3
                }
            }
            .map { it.address }
            .distinct()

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
 * runs out of audio (camera disconnected, Wi-Fi stall) and never drifts far ahead
 * (publisher clock slightly fast, bursts after a stall).
 */
class ExternalAudioPacer(
    private val sampleRate: Int = 44_100,
    private val maxLagNs: Long = 300_000_000L,
    private val targetLagNs: Long = 100_000_000L,
    private val maxLeadNs: Long = 500_000_000L,
) {
    /** Number of silent frames to insert so the stream stays at most [maxLagNs] behind real time. */
    fun silenceFramesNeeded(elapsedNs: Long, framesCaptured: Long): Long {
        val lagNs = elapsedNs - framesToNs(framesCaptured)
        if (lagNs <= maxLagNs) return 0L
        return nsToFrames(lagNs - targetLagNs).coerceAtLeast(0L)
    }

    /** True when the stream is already more than [maxLeadNs] ahead of real time. */
    fun shouldDrop(elapsedNs: Long, framesCaptured: Long): Boolean =
        framesToNs(framesCaptured) - elapsedNs > maxLeadNs

    private fun framesToNs(frames: Long): Long = frames * 1_000_000_000L / sampleRate

    private fun nsToFrames(ns: Long): Long = ns * sampleRate / 1_000_000_000L
}
