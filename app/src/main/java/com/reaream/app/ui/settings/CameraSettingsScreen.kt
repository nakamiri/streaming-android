package com.reaream.app.ui.settings

import android.hardware.camera2.CameraManager
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.reaream.app.camera.getVideoStabilizationSupport
import com.reaream.app.data.model.CameraSettings
import com.reaream.app.data.model.VideoSourceMode
import com.reaream.app.data.model.VideoStabilizationMode
import com.reaream.app.streaming.ingest.IngestAddresses
import com.reaream.app.streaming.ingest.RtmpIngestStatus
import com.reaream.app.ui.Screen
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CameraSettingsScreen(
    camera: CameraSettings,
    onBack: () -> Unit,
    onUpdate: (CameraSettings) -> Unit,
    rtmpIngestStatus: RtmpIngestStatus = RtmpIngestStatus(),
) {
    val context = LocalContext.current
    val cameraManager = remember(context) {
        context.getSystemService(CameraManager::class.java)
    }
    val stabilizationSupport = remember(cameraManager, camera.useFrontCamera) {
        getVideoStabilizationSupport(cameraManager, camera.useFrontCamera)
    }
    val hasElectronicStabilization = stabilizationSupport.electronicMode != null
    val hasOpticalStabilization = stabilizationSupport.hasOpticalStabilization
    val selectedCameraLabel = if (camera.useFrontCamera) "front" else "back"
    val stabilizationSubtitle = buildString {
        append("Selected camera: $selectedCameraLabel\n")
        append(if (hasOpticalStabilization) {
            "Optical stabilization is available"
        } else {
            "Optical stabilization is not available"
        })
        append("\n")
        append(
            when (stabilizationSupport.electronicMode) {
                android.hardware.camera2.CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> {
                    "Electronic stabilization is available as Preview stabilization"
                }
                null -> "Electronic stabilization is not available"
                else -> "Electronic stabilization is available as Video stabilization"
            }
        )
        append("\nAuto prefers optical, then falls back to electronic")
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Camera") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState()),
        ) {
            VideoSourceSection(camera, rtmpIngestStatus, onUpdate)

            if (camera.videoSource == VideoSourceMode.CAMERA) {
                HorizontalDivider()

                SwitchItem(
                    title = "Use Front Camera",
                    subtitle = "Use the front-facing camera by default",
                    checked = camera.useFrontCamera,
                    onCheckedChange = { onUpdate(camera.copy(useFrontCamera = it)) },
                )

                SwitchItem(
                    title = "Mirror Front Camera",
                    subtitle = "Mirror the preview when using front camera",
                    checked = camera.mirrorFrontCamera,
                    onCheckedChange = { onUpdate(camera.copy(mirrorFrontCamera = it)) },
                )

                ListItem(
                    headlineContent = { Text("Stabilization Mode") },
                    supportingContent = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(stabilizationSubtitle)
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                VideoStabilizationMode.entries.forEachIndexed { index, mode ->
                                    val enabled = when (mode) {
                                        VideoStabilizationMode.AUTO -> hasOpticalStabilization || hasElectronicStabilization
                                        VideoStabilizationMode.OPTICAL -> hasOpticalStabilization
                                        VideoStabilizationMode.ELECTRONIC -> hasElectronicStabilization
                                    }
                                    SegmentedButton(
                                        selected = camera.stabilizationMode == mode,
                                        enabled = enabled,
                                        onClick = {
                                            onUpdate(
                                                camera.copy(
                                                    videoStabilization = mode == VideoStabilizationMode.ELECTRONIC,
                                                    stabilizationMode = mode,
                                                )
                                            )
                                        },
                                        shape = SegmentedButtonDefaults.itemShape(
                                            index = index,
                                            count = VideoStabilizationMode.entries.size,
                                        ),
                                    ) {
                                        Text(mode.displayName)
                                    }
                                }
                            }
                        }
                    },
                )

                SwitchItem(
                    title = "Auto Focus",
                    subtitle = "Enable continuous auto focus",
                    checked = camera.autoFocus,
                    onCheckedChange = { onUpdate(camera.copy(autoFocus = it)) },
                )

                ListItem(
                    headlineContent = { Text("Zoom Level") },
                    supportingContent = {
                        Column {
                            Text("${String.format(Locale.getDefault(), "%.1f", camera.zoomLevel)}x")
                            Slider(
                                value = camera.zoomLevel,
                                onValueChange = { onUpdate(camera.copy(zoomLevel = it)) },
                                valueRange = 1f..10f,
                            )
                        }
                    },
                )
            }
        }
    }
}

@Composable
fun SwitchItem(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = {
            Switch(
                checked = checked,
                enabled = enabled,
                onCheckedChange = onCheckedChange,
            )
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoSourceSection(
    camera: CameraSettings,
    status: RtmpIngestStatus,
    onUpdate: (CameraSettings) -> Unit,
) {
    ListItem(
        headlineContent = { Text("Video Source") },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (camera.videoSource == VideoSourceMode.RTMP_RECEIVE) {
                        "Receive RTMP from a device that can stream it (action cam, another app) " +
                            "on this phone's hotspot or Wi-Fi, and restream it with widgets. " +
                            "The stream keeps the received frame rate; the stream's FPS setting is not used."
                    } else {
                        "Use this phone's camera"
                    },
                )
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    VideoSourceMode.entries.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = camera.videoSource == mode,
                            onClick = { onUpdate(camera.copy(videoSource = mode)) },
                            shape = SegmentedButtonDefaults.itemShape(
                                index = index,
                                count = VideoSourceMode.entries.size,
                            ),
                        ) {
                            Text(mode.displayName)
                        }
                    }
                }
            }
        },
    )

    // Above the return: the save on leaving runs after the composition that drops this section.
    val latestCamera by rememberUpdatedState(camera)
    val latestOnUpdate by rememberUpdatedState(onUpdate)

    if (camera.videoSource != VideoSourceMode.RTMP_RECEIVE) return

    val focusManager = LocalFocusManager.current

    var portText by remember(camera.rtmpReceivePort) { mutableStateOf(camera.rtmpReceivePort.toString()) }
    val parsedPort = portText.toIntOrNull()
    val portValid = parsedPort != null && parsedPort in IngestAddresses.MIN_PORT..IngestAddresses.MAX_PORT
    // Focus loss and leaving can both fire before the saved port comes back, so the same port is sent once.
    val sentPort = remember { intArrayOf(0) }
    // Saving restarts the receive server, so the port is saved once typing ends, not on each digit.
    val commitPort = {
        val current = latestCamera
        if (portValid && parsedPort != current.rtmpReceivePort && parsedPort != sentPort[0]) {
            sentPort[0] = parsedPort!!
            latestOnUpdate(current.copy(rtmpReceivePort = parsedPort))
        }
    }
    val latestCommitPort by rememberUpdatedState(commitPort)
    DisposableEffect(Unit) { onDispose { latestCommitPort() } }
    var portFocused by remember { mutableStateOf(false) }
    ListItem(
        headlineContent = { Text("RTMP Receive Port") },
        supportingContent = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = portText,
                    onValueChange = { value -> portText = value.filter(Char::isDigit).take(5) },
                    modifier = Modifier.onFocusChanged { state ->
                        if (portFocused && !state.isFocused) commitPort()
                        portFocused = state.isFocused
                    },
                    singleLine = true,
                    isError = !portValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    supportingText = {
                        Text("${IngestAddresses.MIN_PORT}-${IngestAddresses.MAX_PORT} (default ${IngestAddresses.DEFAULT_PORT})")
                    },
                )
                val urls = status.urls
                if (urls.isEmpty()) {
                    Text("Turn on the hotspot (or join the same Wi-Fi) and connect the RTMP source to see the receive URL")
                } else {
                    Text("Set this as the RTMP URL on the source:")
                    urls.forEach { Text(it) }
                }
                Text(
                    "Audio Source switches to RTMP automatically when it was Microphone. " +
                        "Anyone on the same network can push to this port while it is open.",
                )
            }
        },
    )
}
