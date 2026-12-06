package com.reaream.app.data.model

import kotlinx.serialization.Serializable

@Serializable
data class StreamConfig(
    val name: String = "Default",
    val url: String = "",
    val streamKey: String = "",
    val protocol: StreamProtocol = StreamProtocol.RTMP,
    val videoBitrate: Int = 5000,
    val audioBitrate: Int = 128,
    val resolution: Resolution = Resolution.HD_1080,
    val fps: Int = 30,
    val videoCodec: VideoCodec = VideoCodec.H264,
    val adaptiveBitrate: Boolean = false,
    val autoReconnect: Boolean = false,
    val autoReconnectAttempts: Int = DEFAULT_AUTO_RECONNECT_ATTEMPTS,
    val autoReconnectDelaySeconds: Int = DEFAULT_AUTO_RECONNECT_DELAY_SECONDS,
    val srtLatency: Int = 2000,
    val authType: AuthType = AuthType.STREAM_KEY,
    // Unused: every stream uses the signed-in account, YouTubeAuthManager.account.
    val youtubeChannelId: String = "",
    val youtubeChannelName: String = "",
    val youtubeBroadcastTitle: String = "",
    val youtubeBroadcastId: String = "",
    val youtubePrivacy: YouTubePrivacy = YouTubePrivacy.UNLISTED,
    val youtubeLatency: YouTubeLatency = YouTubeLatency.NORMAL,
    val youtubeAutoStart: Boolean = true,
    val youtubeAutoStop: Boolean = true,
)

const val DEFAULT_AUTO_RECONNECT_ATTEMPTS = 5
const val MIN_AUTO_RECONNECT_ATTEMPTS = 1
const val MAX_AUTO_RECONNECT_ATTEMPTS = 10
const val DEFAULT_AUTO_RECONNECT_DELAY_SECONDS = 3
const val MIN_AUTO_RECONNECT_DELAY_SECONDS = 1
const val MAX_AUTO_RECONNECT_DELAY_SECONDS = 30

fun Int.clampAutoReconnectAttempts(): Int =
    coerceIn(MIN_AUTO_RECONNECT_ATTEMPTS, MAX_AUTO_RECONNECT_ATTEMPTS)

fun Int.clampAutoReconnectDelaySeconds(): Int =
    coerceIn(MIN_AUTO_RECONNECT_DELAY_SECONDS, MAX_AUTO_RECONNECT_DELAY_SECONDS)

val VIDEO_BITRATE_KBPS_LIMITS = 100..100_000
val AUDIO_BITRATE_KBPS_LIMITS = 32..320

/** Numbers typed into the stream form, kept inside what the encoders can be configured with. */
fun StreamConfig.withEncoderLimits(): StreamConfig = copy(
    videoBitrate = videoBitrate.coerceIn(VIDEO_BITRATE_KBPS_LIMITS),
    audioBitrate = audioBitrate.coerceIn(AUDIO_BITRATE_KBPS_LIMITS),
    fps = fps.coerceIn(1, 60),
    srtLatency = srtLatency.coerceIn(0, 10_000),
)

@Serializable
enum class AuthType {
    STREAM_KEY,
    YOUTUBE_OAUTH,
}

@Serializable
enum class YouTubePrivacy(val apiValue: String, val displayName: String) {
    PUBLIC("public", "公開"),
    UNLISTED("unlisted", "限定公開"),
    PRIVATE("private", "非公開"),
}

@Serializable
enum class YouTubeLatency(val apiValue: String, val displayName: String, val description: String) {
    NORMAL("normal", "通常", "安定性重視・遅延15〜30秒"),
    LOW("low", "低遅延", "遅延7〜15秒"),
    ULTRA_LOW("ultraLow", "超低遅延", "遅延2〜7秒・高ビットレート非対応"),
}

@Serializable
enum class StreamProtocol(val displayName: String) {
    RTMP("RTMP"),
    RTMPS("RTMPS"),
    SRT("SRT"),
    RIST("RIST"),
}

@Serializable
enum class Resolution(val width: Int, val height: Int, val displayName: String) {
    HD_720(1280, 720, "720p"),
    HD_1080(1920, 1080, "1080p"),
    UHD_4K(3840, 2160, "4K"),
}

@Serializable
enum class VideoCodec(val displayName: String) {
    H264("H.264"),
    H265("H.265 (HEVC)"),
}

fun StreamProtocol.usesRtmpTransport(): Boolean = this == StreamProtocol.RTMP || this == StreamProtocol.RTMPS

fun StreamConfig.startValidationError(): String? = when {
    url.isBlank() -> "配信URLが設定されていません。設定画面でURLを入力してください。"
    protocol == StreamProtocol.RIST -> "RIST 配信はまだ実装されていません。"
    protocol == StreamProtocol.SRT -> "SRT 配信はまだ実装されていません。"
    protocol.usesRtmpTransport() && videoCodec != VideoCodec.H264 ->
        "RTMP/RTMPS 配信は現在 H.264 のみサポートしています。"
    else -> null
}

/** What stops a stream from being saved: everything that would stop it from starting. */
fun StreamConfig.saveValidationError(): String? {
    // An account-linked stream gets its URL from YouTube at start, so a blank one is not a mistake.
    val urlFilledAtStart = authType == AuthType.YOUTUBE_OAUTH && url.isBlank()
    return (if (urlFilledAtStart) copy(url = YOUTUBE_RTMP_URL) else this).startValidationError()
}

const val YOUTUBE_RTMP_URL = "rtmp://a.rtmp.youtube.com/live2"

/** What stops an edited stream from being saved; a blank URL is allowed so a stream can be filled in later. */
fun StreamConfig.editValidationError(): String? =
    (if (url.isBlank()) copy(url = YOUTUBE_RTMP_URL) else this).startValidationError()
