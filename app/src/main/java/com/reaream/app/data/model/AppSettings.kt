package com.reaream.app.data.model

import com.reaream.app.dji.DjiChoices
import com.reaream.app.dji.DjiImageStabilization
import com.reaream.app.dji.DjiModel
import com.reaream.app.dji.DjiResolution
import com.reaream.app.dji.DjiVideoCodec
import kotlinx.serialization.Serializable
import kotlin.math.roundToInt

@Serializable
data class AppSettings(
    val streams: List<StreamConfig> = listOf(StreamConfig()),
    val selectedStreamIndex: Int = 0,
    val camera: CameraSettings = CameraSettings(),
    val audio: AudioSettings = AudioSettings(),
    val display: DisplaySettings = DisplaySettings(),
    val chat: ChatSettings = ChatSettings(),
    val recording: RecordingSettings = RecordingSettings(),
    val widgets: WidgetSettings = WidgetSettings(),
    val dji: DjiSettings = DjiSettings(),
) {
    val currentStream: StreamConfig
        get() = streams.getOrElse(selectedStreamIndex) { StreamConfig() }
}

@Serializable
data class CameraSettings(
    val useFrontCamera: Boolean = false,
    val mirrorFrontCamera: Boolean = true,
    val videoStabilization: Boolean = false,
    val stabilizationMode: VideoStabilizationMode = if (videoStabilization) {
        VideoStabilizationMode.ELECTRONIC
    } else {
        VideoStabilizationMode.AUTO
    },
    val autoFocus: Boolean = true,
    val zoomLevel: Float = 1f,
    val videoSource: VideoSourceMode = VideoSourceMode.CAMERA,
    val rtmpReceivePort: Int = 1935,
)

@Serializable
enum class VideoSourceMode(val displayName: String) {
    CAMERA("Camera"),
    RTMP_RECEIVE("RTMP Receive"),
}

@Serializable
enum class VideoStabilizationMode(val displayName: String) {
    AUTO("Auto"),
    OPTICAL("Optical"),
    ELECTRONIC("Electronic"),
}

@Serializable
data class AudioSettings(
    val muted: Boolean = false,
    val gain: Float = 1f,
    val inputMode: AudioInputMode = AudioInputMode.MICROPHONE,
    val toneFrequencyHz: Int = 1000,
)

@Serializable
enum class AudioInputMode(val displayName: String) {
    MICROPHONE("Microphone"),
    TEST_TONE("Test Tone"),
    RTMP_RECEIVE("RTMP"),
}

@Serializable
data class DisplaySettings(
    val showChat: Boolean = true,
    val showStreamInfo: Boolean = true,
    val showDeviceTemperature: Boolean = true,
    val showAudioLevel: Boolean = true,
    val showBitrate: Boolean = true,
    val showFps: Boolean = true,
    val showUptime: Boolean = true,
)

@Serializable
data class ChatSettings(
    val enabled: Boolean = true,
    val fontSize: Int = 14,
    val twitchChannelName: String = "",
    val twitchAccessToken: String = "",
    val youtubeVideoId: String = "",
)

@Serializable
data class RecordingSettings(
    val enabled: Boolean = false,
    val videoBitrate: Int = 10000,
)

@Serializable
data class WidgetSettings(
    val clockWidget: ClockWidgetConfig = ClockWidgetConfig(),
    val locationWidget: LocationWidgetConfig = LocationWidgetConfig(),
    val speedWidget: SpeedWidgetConfig = SpeedWidgetConfig(),
    val mapWidget: MapWidgetConfig = MapWidgetConfig(),
    /** RTMP receive: draw the on-screen widgets at the scale the video is shown at, so they look as in the stream. */
    val scalePreviewToVideo: Boolean = true,
) {
    /** Default sizes, and default positions for the given orientation; the other orientation is kept. */
    fun withDefaultLayout(landscape: Boolean): WidgetSettings {
        val clock = ClockWidgetConfig()
        val location = LocationWidgetConfig()
        val speed = SpeedWidgetConfig()
        val map = MapWidgetConfig()
        return copy(
            clockWidget = clockWidget
                .withPosition(landscape, clock.xFor(landscape), clock.yFor(landscape))
                .copy(fontSize = clock.fontSize),
            locationWidget = locationWidget
                .withPosition(landscape, location.xFor(landscape), location.yFor(landscape))
                .copy(fontSize = location.fontSize),
            speedWidget = speedWidget
                .withPosition(landscape, speed.xFor(landscape), speed.yFor(landscape))
                .copy(fontSize = speed.fontSize),
            mapWidget = mapWidget
                .withPosition(landscape, map.xFor(landscape), map.yFor(landscape))
                .copy(sizeDp = map.sizeDp),
        )
    }
}

/**
 * Widget positions are fractions of the video frame, and a portrait and a landscape frame keep
 * separate positions. The frame decides which set applies, so the preview must ask with the
 * frame's orientation, not the screen's.
 */
fun isLandscapeFrame(width: Int, height: Int): Boolean = width > height

@Serializable
data class ClockWidgetConfig(
    val enabled: Boolean = false,
    val format: ClockFormat = ClockFormat.HH_MM_SS,
    val x: Float = 1.0f,
    val y: Float = 0.01f,
    val fontSize: Int = 14,
    val landscapeX: Float = 1.0f,
    val landscapeY: Float = 0.02f,
) {
    fun xFor(landscape: Boolean): Float = if (landscape) landscapeX else x
    fun yFor(landscape: Boolean): Float = if (landscape) landscapeY else y
    fun withPosition(landscape: Boolean, x: Float, y: Float): ClockWidgetConfig =
        if (landscape) copy(landscapeX = x, landscapeY = y) else copy(x = x, y = y)
}


@Serializable
data class LocationWidgetConfig(
    val enabled: Boolean = false,
    val x: Float = 1.0f,
    val y: Float = 0.10f,
    val fontSize: Int = 12,
    val landscapeX: Float = 1.0f,
    val landscapeY: Float = 0.26f,
) {
    fun xFor(landscape: Boolean): Float = if (landscape) landscapeX else x
    fun yFor(landscape: Boolean): Float = if (landscape) landscapeY else y
    fun withPosition(landscape: Boolean, x: Float, y: Float): LocationWidgetConfig =
        if (landscape) copy(landscapeX = x, landscapeY = y) else copy(x = x, y = y)
}


@Serializable
data class SpeedWidgetConfig(
    val enabled: Boolean = false,
    val x: Float = 1.0f,
    val y: Float = 0.055f,
    val fontSize: Int = 14,
    val unit: SpeedUnit = SpeedUnit.KMH,
    val landscapeX: Float = 1.0f,
    val landscapeY: Float = 0.14f,
) {
    fun xFor(landscape: Boolean): Float = if (landscape) landscapeX else x
    fun yFor(landscape: Boolean): Float = if (landscape) landscapeY else y
    fun withPosition(landscape: Boolean, x: Float, y: Float): SpeedWidgetConfig =
        if (landscape) copy(landscapeX = x, landscapeY = y) else copy(x = x, y = y)
}


@Serializable
data class MapWidgetConfig(
    val enabled: Boolean = false,
    val x: Float = 0.01f,
    val y: Float = 0.01f,
    val sizeDp: Int = 120,
    val zoom: Int = 15,
    val showMarker: Boolean = true,
    // Bottom left: the top left of a landscape screen holds the on-screen stream info.
    val landscapeX: Float = 0.01f,
    val landscapeY: Float = 0.98f,
) {
    fun xFor(landscape: Boolean): Float = if (landscape) landscapeX else x
    fun yFor(landscape: Boolean): Float = if (landscape) landscapeY else y
    fun withPosition(landscape: Boolean, x: Float, y: Float): MapWidgetConfig =
        if (landscape) copy(landscapeX = x, landscapeY = y) else copy(x = x, y = y)

    /** Side of the map in stream pixels, rounded as Compose rounds `sizeDp.dp`, so the preview shows it unscaled. */
    fun sizePx(density: Float): Int = (sizeDp * density).roundToInt().coerceAtLeast(1)
}


@Serializable
enum class SpeedUnit(val displayName: String, val label: String) {
    KMH("km/h", "km/h"),
    MPH("mph", "mph"),
}

@Serializable
enum class ClockFormat(val pattern: String, val displayName: String) {
    HH_MM("HH:mm", "24時間 (HH:mm)"),
    HH_MM_SS("HH:mm:ss", "24時間 (HH:mm:ss)"),
    TWELVE_HOUR("hh:mm a", "12時間 (hh:mm a)"),
}

/** The DJI camera told over Bluetooth to stream to this phone. The Wi-Fi password is kept in [DjiSecrets]. */
@Serializable
data class DjiSettings(
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val model: DjiModel = DjiModel.UNKNOWN,
    val wifiSsid: String = "",
    val resolution: DjiResolution = DjiResolution.R1080P,
    val fps: Int = DjiChoices.DEFAULT_FPS,
    /** Null picks one for the resolution. */
    val bitrateKbps: Int? = null,
    val videoCodec: DjiVideoCodec = DjiVideoCodec.H265,
    val imageStabilization: DjiImageStabilization = DjiImageStabilization.OFF,
    /** Networks the camera has streamed over, newest first: the phone's hotspot name cannot be read, only remembered. */
    val recentWifiSsids: List<String> = emptyList(),
    /** The receive URL last sent to the camera, used again while the phone still has it. */
    val lastRtmpUrl: String? = null,
) {
    fun withRecentWifiSsid(ssid: String): DjiSettings =
        copy(recentWifiSsids = (listOf(ssid) + recentWifiSsids.filter { it != ssid }).take(MAX_RECENT_SSIDS))

    private companion object {
        const val MAX_RECENT_SSIDS = 5
    }
}
