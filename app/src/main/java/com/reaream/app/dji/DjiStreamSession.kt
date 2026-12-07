// Ported from Moblin (https://github.com/eerimoq/moblin), Copyright (c) 2023 Erik Moqvist, MIT License.
package com.reaream.app.dji

enum class DjiState {
    IDLE,
    DISCOVERING,
    CONNECTING,
    CHECKING_IF_PAIRED,
    PAIRING,
    CLEANING_UP,
    PREPARING_STREAM,
    SETTING_UP_WIFI,
    WIFI_SETUP_FAILED,
    CONFIGURING,
    STARTING_STREAM,
    STREAMING,
    STOPPING_STREAM,
}

/** What the camera is told to stream, and where. */
class DjiStartRequest(
    val model: DjiModel,
    val wifiSsid: String,
    val wifiPassword: String,
    val rtmpUrl: String,
    val resolution: DjiResolution,
    val fps: Int,
    val bitrateKbps: Int,
    val videoCodec: DjiVideoCodec,
    val imageStabilization: DjiImageStabilization,
) {
    /** Null when the camera can be sent this request; otherwise what is wrong with it. */
    fun problem(): String? = when {
        wifiSsid.isEmpty() -> "Wi-Fi のネットワーク名を入れてください。"
        wifiPassword.isEmpty() -> "Wi-Fi のパスワードを入れてください。"
        DjiPayloads.wifi(wifiSsid, wifiPassword).size > DjiMessage.MAX_PAYLOAD_SIZE ||
            wifiSsid.toByteArray().size > 255 || wifiPassword.toByteArray().size > 255 ->
            "Wi-Fi のネットワーク名とパスワードが長すぎます。"
        !rtmpUrl.startsWith("rtmp://") -> "送り先は rtmp:// で始まる URL にしてください。"
        DjiStreamSession.startPayload(this).size > DjiMessage.MAX_PAYLOAD_SIZE -> "送り先の URL が長すぎます。"
        else -> null
    }
}

/**
 * The camera's side of a live stream over BLE: which command goes next, given the camera's answers.
 * Knows nothing about Bluetooth; [send] writes a frame, and [sensitive] marks the one holding the Wi-Fi password.
 */
internal class DjiStreamSession(
    private val request: DjiStartRequest,
    private val send: (message: DjiMessage, sensitive: Boolean) -> Unit,
) {
    var state: DjiState = DjiState.CONNECTING
        private set
    var batteryPercentage: Int? = null
        private set

    /** Notifications from the camera are on; the pairing check can go out. */
    fun onNotificationsReady() {
        if (state != DjiState.CONNECTING) return
        send(DjiMessage(PAIR_TARGET, PAIR_ID, PAIR_TYPE, DjiPayloads.pair(PAIR_PIN_CODE)), false)
        state = DjiState.CHECKING_IF_PAIRED
    }

    fun onMessage(message: DjiMessage) {
        when (state) {
            DjiState.CHECKING_IF_PAIRED -> if (message.id == PAIR_ID) {
                if (message.payload.contentEquals(ALREADY_PAIRED)) cleanUp() else state = DjiState.PAIRING
            }
            // The camera says nothing specific when the user approves the pairing on its screen.
            DjiState.PAIRING -> cleanUp()
            DjiState.CLEANING_UP -> if (message.id == STOP_ID) {
                send(DjiMessage(PREPARE_TARGET, PREPARE_ID, PREPARE_TYPE, DjiPayloads.PREPARE), false)
                state = DjiState.PREPARING_STREAM
            }
            DjiState.PREPARING_STREAM -> if (message.id == PREPARE_ID) {
                val payload = DjiPayloads.wifi(request.wifiSsid, request.wifiPassword)
                send(DjiMessage(WIFI_TARGET, WIFI_ID, WIFI_TYPE, payload), true)
                state = DjiState.SETTING_UP_WIFI
            }
            DjiState.SETTING_UP_WIFI -> if (message.id == WIFI_ID) onWifiResult(message.payload)
            DjiState.CONFIGURING -> if (message.id == CONFIGURE_ID) startStreaming()
            DjiState.STARTING_STREAM -> if (message.id == START_ID) state = DjiState.STREAMING
            DjiState.STREAMING -> if (message.type == STATUS_TYPE) {
                DjiPayloads.batteryPercentage(message.payload)?.let { batteryPercentage = it }
            }
            DjiState.STOPPING_STREAM -> if (message.id == STOP_ID) state = DjiState.IDLE
            else -> Unit
        }
    }

    /** Asks the camera to stop; the session is over when [state] turns [DjiState.IDLE]. */
    fun stop() {
        if (state == DjiState.IDLE || state == DjiState.WIFI_SETUP_FAILED) return
        sendStop()
        state = DjiState.STOPPING_STREAM
    }

    private fun cleanUp() {
        sendStop()
        state = DjiState.CLEANING_UP
    }

    private fun sendStop() = send(DjiMessage(STOP_TARGET, STOP_ID, STOP_TYPE, DjiPayloads.STOP), false)

    private fun onWifiResult(payload: ByteArray) {
        if (!payload.contentEquals(WIFI_OK)) {
            state = DjiState.WIFI_SETUP_FAILED
            return
        }
        val osmoAction5 = when (request.model) {
            DjiModel.OSMO_ACTION_4, DjiModel.OSMO_ACTION_6 -> false
            DjiModel.OSMO_ACTION_5_PRO, DjiModel.OSMO_360 -> true
            else -> null
        }
        if (osmoAction5 == null) {
            startStreaming()
            return
        }
        val payload = DjiPayloads.configure(request.imageStabilization, osmoAction5)
        send(DjiMessage(CONFIGURE_TARGET, CONFIGURE_ID, CONFIGURE_TYPE, payload), false)
        state = DjiState.CONFIGURING
    }

    private fun startStreaming() {
        send(DjiMessage(START_TARGET, START_ID, START_TYPE, startPayload(request)), false)
        if (request.model.hasNewProtocol) {
            send(DjiMessage(STOP_TARGET, STOP_ID, STOP_TYPE, DjiPayloads.CONFIRM_START), false)
        }
        state = DjiState.STARTING_STREAM
    }

    companion object {
        // Moblin's values; the camera answers with the same ID.
        private const val PAIR_ID = 0x8092
        private const val STOP_ID = 0xEAC8
        private const val PREPARE_ID = 0x8C12
        private const val WIFI_ID = 0x8C19
        private const val START_ID = 0x8C2C
        private const val CONFIGURE_ID = 0x8C2D

        private const val PAIR_TARGET = 0x0702
        private const val STOP_TARGET = 0x0802
        private const val PREPARE_TARGET = 0x0802
        private const val WIFI_TARGET = 0x0702
        private const val CONFIGURE_TARGET = 0x0102
        private const val START_TARGET = 0x0802

        private const val PAIR_TYPE = 0x450740
        private const val STOP_TYPE = 0x8E0240
        private const val PREPARE_TYPE = 0xE10240
        private const val WIFI_TYPE = 0x470740
        private const val CONFIGURE_TYPE = 0x8E0240
        private const val START_TYPE = 0x780840
        private const val STATUS_TYPE = 0x020D00

        // The camera remembers the app by this code once the user approves it.
        private const val PAIR_PIN_CODE = "rrmd"
        private val ALREADY_PAIRED = byteArrayOf(0x00, 0x01)
        private val WIFI_OK = byteArrayOf(0x00, 0x00)

        fun startPayload(request: DjiStartRequest): ByteArray {
            val middle = when (request.model) {
                DjiModel.OSMO_POCKET_4, DjiModel.OSMO_POCKET_4_PRO -> DjiPayloads.OSMO_POCKET_4_MIDDLE
                DjiModel.OSMO_ACTION_6 -> DjiPayloads.OSMO_ACTION_6_MIDDLE
                else -> return DjiPayloads.start(
                    request.rtmpUrl, request.resolution, request.fps, request.bitrateKbps,
                )
            }
            return DjiPayloads.start2(
                request.rtmpUrl, request.resolution, request.fps, request.bitrateKbps, request.videoCodec, middle,
            )
        }
    }
}
