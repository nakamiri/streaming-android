package com.reaream.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.reaream.app.data.model.AuthType
import com.reaream.app.data.model.StreamConfig
import com.reaream.app.data.model.VideoSourceMode
import com.reaream.app.ui.settings.*
import com.reaream.app.ui.stream.CameraBinding
import com.reaream.app.ui.stream.DjiPanel
import com.reaream.app.ui.stream.StreamScreen
import com.reaream.app.ui.stream.liveCaptureFps
import com.reaream.app.ui.stream.streamForCamera

@Composable
fun ReareamApp(
    viewModel: MainViewModel,
    modifier: Modifier = Modifier,
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val streamState by viewModel.streamState.collectAsStateWithLifecycle()
    val torchEnabled by viewModel.torchEnabled.collectAsStateWithLifecycle()
    val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
    val chatMessages by viewModel.chatManager.messages.collectAsStateWithLifecycle()
    val currentLocation by viewModel.locationProvider.location.collectAsStateWithLifecycle()
    val currentAddress by viewModel.locationProvider.address.collectAsStateWithLifecycle()
    val speedKmh by viewModel.locationProvider.speedKmh.collectAsStateWithLifecycle()
    val locationAccess by viewModel.locationProvider.access.collectAsStateWithLifecycle()
    val mapBitmap by viewModel.mapTileProvider.mapBitmap.collectAsStateWithLifecycle()
    val youtubeSetupError by viewModel.youtubeSetupError.collectAsStateWithLifecycle()
    val youtubeLiveUrl by viewModel.youtubeLiveUrl.collectAsStateWithLifecycle()
    val broadcastPicker by viewModel.broadcastPicker.collectAsStateWithLifecycle()
    val stopConfirmVisible by viewModel.stopConfirmVisible.collectAsStateWithLifecycle()
    val screenBlackoutEnabled by viewModel.screenBlackoutEnabled.collectAsStateWithLifecycle()
    val rtmpIngestStatus by viewModel.rtmpIngestStatus.collectAsStateWithLifecycle()
    val djiStatus by viewModel.djiController.status.collectAsStateWithLifecycle()
    val djiDiscovered by viewModel.djiController.discovered.collectAsStateWithLifecycle()
    val djiDiscovering by viewModel.djiController.discovering.collectAsStateWithLifecycle()
    val youtubeAccount by viewModel.youtubeAuthManager.account.collectAsStateWithLifecycle()

    // A new sign-in has no channel name yet; every screen shows the one fetched here.
    val youtubeSignInCount by viewModel.youtubeAuthManager.signInCount.collectAsStateWithLifecycle()
    LaunchedEffect(youtubeAccount, youtubeSignInCount) {
        if (youtubeAccount?.channelName?.isBlank() == true) viewModel.youtubeApiClient.refreshSignedInChannel()
    }

    // Handle system back: go to previous screen instead of exiting app
    BackHandler(enabled = currentScreen !is Screen.Stream) {
        viewModel.navigateBack()
    }

    // The stream screen binds the camera. Switching the video source back to the camera in Settings while live
    // would leave the stream without a picture until that screen returns, so the camera is bound from here.
    val live = streamState.isStreaming || streamState.isConnecting
    val startPending by viewModel.startPending.collectAsStateWithLifecycle()
    val youtubeBroadcastId by viewModel.youtubeBroadcastId.collectAsStateWithLifecycle()
    // Kept across visits so an operation still running after leaving the screen is known on return.
    // Every sign-in may be another account; the channel name filled in after one is not a new account.
    val broadcastList = remember(youtubeAccount == null, youtubeSignInCount) { BroadcastList(viewModel.youtubeApiClient) }
    // Ending a YouTube broadcast needs the account that started it.
    val youtubeAccountLocked = startPending || (live && youtubeLiveUrl != null)
    val cameraIsSource = settings.camera.videoSource != VideoSourceMode.RTMP_RECEIVE
    var cameraSwitchedOnInSettings by rememberSaveable { mutableStateOf(false) }
    var lastCameraIsSource by rememberSaveable { mutableStateOf(cameraIsSource) }
    LaunchedEffect(cameraIsSource, live, currentScreen is Screen.Stream) {
        if (currentScreen is Screen.Stream || !live) {
            cameraSwitchedOnInSettings = false
        } else if (cameraIsSource && !lastCameraIsSource) {
            cameraSwitchedOnInSettings = true
        }
        lastCameraIsSource = cameraIsSource
    }
    if (cameraSwitchedOnInSettings && live && currentScreen !is Screen.Stream) {
        val cameraStream = streamForCamera(settings.currentStream, viewModel.streamingEngine.getCurrentConfig(), streamState)
        CameraBinding(
            engine = viewModel.streamingEngine,
            cameraEnabled = cameraIsSource,
            useFrontCamera = settings.camera.useFrontCamera,
            stabilizationMode = settings.camera.stabilizationMode,
            torchEnabled = torchEnabled,
            fps = liveCaptureFps(cameraStream.fps, streamState.captureFpsLimit),
            fpsFixed = streamState.captureFpsLimit > 0,
            resolution = cameraStream.resolution,
        )
    }

    AnimatedContent(
        targetState = currentScreen,
        label = "screenTransition",
        modifier = modifier,
    ) { screen ->
        when (screen) {
            is Screen.Stream -> StreamScreen(
                settings = settings,
                streamState = streamState,
                chatMessages = chatMessages,
                torchEnabled = torchEnabled,
                onToggleStreaming = viewModel::toggleStreaming,
                onToggleMute = viewModel::toggleMute,
                onToggleTorch = viewModel::toggleTorch,
                onSwitchCamera = viewModel::switchCamera,
                onOpenSettings = { viewModel.navigate(Screen.Settings) },
                onSetAudioInputMode = viewModel::setAudioInputMode,
                onSetVideoBitrate = viewModel::setVideoBitrate,
                onSetAudioBitrate = viewModel::setAudioBitrate,
                onSetAudioGain = viewModel::setAudioGain,
                onToggleThermalMitigation = viewModel::toggleThermalMitigation,
                onToggleScreenBlackout = viewModel::toggleScreenBlackout,
                onClearError = { viewModel.streamingEngine.clearError() },
                engine = viewModel.streamingEngine,
                screenBlackoutEnabled = screenBlackoutEnabled,
                currentLocation = currentLocation,
                currentAddress = currentAddress,
                speedKmh = speedKmh,
                locationAccess = locationAccess,
                mapBitmap = mapBitmap,
                onUpdateWidgets = viewModel::updateWidgetSettings,
                onPreviewWidgets = viewModel::previewWidgetSettings,
                onRecheckPermission = { viewModel.locationProvider.recheckPermission() },
                onSetDensity = { viewModel.streamingEngine.widgetRenderer.screenDensity = it },
                youtubeSetupError = youtubeSetupError,
                onClearYoutubeError = { viewModel.clearYoutubeSetupError() },
                youtubeLiveUrl = youtubeLiveUrl,
                broadcastPicker = broadcastPicker,
                onSelectBroadcast = viewModel::startWithBroadcast,
                onDismissBroadcastPicker = viewModel::dismissBroadcastPicker,
                stopConfirmVisible = stopConfirmVisible,
                onConfirmStop = viewModel::confirmStop,
                onDismissStopConfirm = viewModel::dismissStopConfirm,
                rtmpIngestStatus = rtmpIngestStatus,
                djiPanel = settings.dji.deviceAddress?.let {
                    DjiPanel(
                        cameraName = settings.dji.model.displayName,
                        status = djiStatus,
                        onStart = viewModel::restartDjiCamera,
                    )
                },
            )

            is Screen.Settings -> SettingsScreen(
                onNavigate = viewModel::navigate,
                onBack = viewModel::navigateBack,
            )

            is Screen.YouTubeBroadcasts -> YouTubeBroadcastsScreen(
                list = broadcastList,
                account = youtubeAccount,
                template = settings.streams.getOrNull(settings.selectedStreamIndex)
                    ?.takeIf { it.authType == AuthType.YOUTUBE_OAUTH }
                    ?: settings.streams.firstOrNull { it.authType == AuthType.YOUTUBE_OAUTH }
                    ?: StreamConfig(name = "YouTube", authType = AuthType.YOUTUBE_OAUTH),
                // A paused broadcast can be ended or deleted from the list; one being streamed to cannot.
                inUseBroadcastId = youtubeBroadcastId.takeIf { live },
                startPending = startPending,
                onBack = viewModel::navigateBack,
                onBroadcastEnded = viewModel::onBroadcastEndedFromList,
                onBroadcastDeleted = viewModel::onBroadcastDeletedFromList,
            )

            is Screen.DjiCamera -> DjiCameraScreen(
                dji = settings.dji,
                status = djiStatus,
                discovered = djiDiscovered,
                discovering = djiDiscovering,
                receivesRtmp = settings.camera.videoSource == VideoSourceMode.RTMP_RECEIVE,
                receiveUrls = rtmpIngestStatus.urls,
                wifiPasswordFor = viewModel::djiWifiPassword,
                onUpdate = viewModel::updateDjiSettings,
                onWifiPasswordChange = viewModel::setDjiWifiPassword,
                onStartDiscovery = viewModel.djiController::startDiscovery,
                onStopDiscovery = viewModel.djiController::stopDiscovery,
                onStart = viewModel::startDjiCamera,
                onStop = viewModel::stopDjiCamera,
                onBack = viewModel::navigateBack,
            )

            is Screen.Licenses -> LicensesScreen(onBack = viewModel::navigateBack)

            is Screen.StreamSettings -> StreamSettingsScreen(
                settings = settings,
                onNavigate = viewModel::navigate,
                onBack = viewModel::navigateBack,
                onSelectStream = viewModel::selectStream,
                onDeleteStream = viewModel::deleteStream,
                youtubeAccount = youtubeAccount,
                isLive = live || startPending,
            )

            is Screen.StreamEdit -> StreamEditScreen(
                streamIndex = screen.index,
                settings = settings,
                isStreaming = streamState.isStreaming,
                onBack = viewModel::navigateBack,
                onSave = viewModel::updateStream,
                youtubeAuthManager = viewModel.youtubeAuthManager,
                youtubeAccount = youtubeAccount,
                accountLocked = youtubeAccountLocked,
                oauthCallback = viewModel.oauthCallback,
            )

            is Screen.CameraSettings -> CameraSettingsScreen(
                camera = settings.camera,
                onBack = viewModel::navigateBack,
                onUpdate = viewModel::updateCameraSettings,
                rtmpIngestStatus = rtmpIngestStatus,
            )

            is Screen.AudioSettings -> AudioSettingsScreen(
                audio = settings.audio,
                isStreaming = streamState.isStreaming,
                onBack = viewModel::navigateBack,
                onUpdate = viewModel::updateAudioSettings,
            )

            is Screen.DisplaySettings -> DisplaySettingsScreen(
                display = settings.display,
                onBack = viewModel::navigateBack,
                onUpdate = viewModel::updateDisplaySettings,
            )

            is Screen.ChatSettings -> ChatSettingsScreen(
                chat = settings.chat,
                onBack = viewModel::navigateBack,
                onUpdate = viewModel::updateChatSettings,
            )

            is Screen.WidgetSettings -> WidgetSettingsScreen(
                widgets = settings.widgets,
                onBack = viewModel::navigateBack,
                onUpdate = viewModel::updateWidgetSettings,
            )

            is Screen.StreamWizard -> StreamWizardScreen(
                onBack = viewModel::navigateBack,
                onSave = { config: StreamConfig ->
                    viewModel.addStreamFromWizard(config)
                },
                youtubeAuthManager = viewModel.youtubeAuthManager,
                youtubeApiClient = viewModel.youtubeApiClient,
                youtubeAccount = youtubeAccount,
                accountLocked = youtubeAccountLocked,
                oauthCallback = viewModel.oauthCallback,
            )
        }
    }
}
