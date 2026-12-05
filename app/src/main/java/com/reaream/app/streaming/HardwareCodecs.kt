package com.reaream.app.streaming

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log

/** One codec the device offers for a MIME type. */
internal data class CodecCandidate(
    val name: String,
    val hardware: Boolean,
    /** False when the codec says it cannot handle the requested size. */
    val supportsSize: Boolean = true,
)

/** The codec that ended up running, for logs and the on-screen status. */
data class SelectedCodec(val name: String, val hardware: Boolean) {
    val label: String get() = if (hardware) "HW" else "SW"
}

/**
 * Picks MediaCodec implementations so the work runs on the media hardware whenever the
 * device has a usable hardware codec, and falls back to software only when it doesn't.
 *
 * Android's createDecoderByType/createEncoderByType usually return a hardware codec first,
 * but not always (some devices list a software codec first for HEVC or for unusual sizes),
 * and they never retry another codec when configure() fails.
 */
internal object HardwareCodecs {
    private const val TAG = "HardwareCodecs"

    /** Hardware codecs that handle the size first, then software ones, then the rest; platform order otherwise. */
    fun rank(candidates: List<CodecCandidate>): List<CodecCandidate> =
        candidates.sortedWith(
            compareBy<CodecCandidate> { !it.supportsSize }.thenBy { !it.hardware },
        )

    /** Name-based guess for devices older than Android 10, which cannot say whether a codec is hardware. */
    fun looksLikeSoftware(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("omx.google.") ||
            n.startsWith("c2.android.") ||
            n.startsWith("omx.ffmpeg.") ||
            n.startsWith("c2.ffmpeg.") ||
            n.contains(".sw.") ||
            n.endsWith(".sw")
    }

    /** Codecs on this device for [mime], best first. */
    fun candidates(mime: String, encoder: Boolean, width: Int = 0, height: Int = 0): List<CodecCandidate> {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList()
        } catch (e: Exception) {
            Log.w(TAG, "Could not list codecs", e)
            emptyList()
        }
        val found = infos.mapNotNull { info -> candidateOf(info, mime, encoder, width, height) }
        return rank(found)
    }

    private fun candidateOf(
        info: MediaCodecInfo,
        mime: String,
        encoder: Boolean,
        width: Int,
        height: Int,
    ): CodecCandidate? {
        if (info.isEncoder != encoder) return null
        val type = info.supportedTypes.firstOrNull { it.equals(mime, ignoreCase = true) } ?: return null
        if (Build.VERSION.SDK_INT >= 29 && info.isAlias) return null
        val hardware = if (Build.VERSION.SDK_INT >= 29) {
            info.isHardwareAccelerated && !info.isSoftwareOnly
        } else {
            !looksLikeSoftware(info.name)
        }
        val supportsSize = if (width > 0 && height > 0) {
            try {
                info.getCapabilitiesForType(type).videoCapabilities?.isSizeSupported(width, height) ?: true
            } catch (_: Exception) {
                true
            }
        } else {
            true
        }
        return CodecCandidate(info.name, hardware, supportsSize)
    }

    /**
     * Creates a codec for [mime], trying hardware first. [setup] configures and starts it;
     * when it throws, the codec is released and the next candidate is tried.
     */
    fun <T> create(
        mime: String,
        encoder: Boolean,
        width: Int = 0,
        height: Int = 0,
        setup: (MediaCodec) -> T,
    ): Pair<T, SelectedCodec> {
        val candidates = candidates(mime, encoder, width, height)
        var lastError: Exception? = null
        for (candidate in candidates) {
            val codec = try {
                MediaCodec.createByCodecName(candidate.name)
            } catch (e: Exception) {
                lastError = e
                continue
            }
            try {
                val result = setup(codec)
                val selected = SelectedCodec(candidate.name, candidate.hardware)
                Log.i(TAG, "Using ${selected.label} ${if (encoder) "encoder" else "decoder"} ${candidate.name} for $mime")
                return result to selected
            } catch (e: Exception) {
                Log.w(TAG, "${candidate.name} could not start for $mime, trying the next codec", e)
                lastError = e
                try {
                    codec.release()
                } catch (_: Exception) {
                }
            }
        }
        if (candidates.isEmpty()) {
            // No list (or an unusual device): let the platform pick.
            val codec = if (encoder) MediaCodec.createEncoderByType(mime) else MediaCodec.createDecoderByType(mime)
            try {
                val result = setup(codec)
                val selected = SelectedCodec(codec.name, !looksLikeSoftware(codec.name))
                return result to selected
            } catch (e: Exception) {
                try {
                    codec.release()
                } catch (_: Exception) {
                }
                throw e
            }
        }
        throw lastError ?: IllegalStateException("No codec for $mime")
    }
}
