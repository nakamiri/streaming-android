package com.reaream.app.ui

import android.app.Application
import android.content.Intent
import android.location.Location
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.reaream.app.chat.ChatManager
import com.reaream.app.data.LocationProvider
import com.reaream.app.data.MapTileProvider
import com.reaream.app.data.SettingsRepository
import com.reaream.app.data.BroadcastNotUsableException
import com.reaream.app.data.YouTubeApiClient
import com.reaream.app.data.YouTubeAuthManager
import com.reaream.app.data.savedBroadcastIdIfListed
import com.reaream.app.data.withoutSavedBroadcast
import com.reaream.app.data.model.*
import com.reaream.app.service.StreamingService
import com.reaream.app.streaming.AudioCapture
import com.reaream.app.streaming.StreamingEngine
import com.reaream.app.streaming.ingest.IngestVideoSink
import com.reaream.app.streaming.ingest.RtmpIngestController
import com.reaream.app.streaming.ingest.RtmpIngestStatus
import com.reaream.app.streaming.ingest.systemInterfaceAddresses
import com.reaream.app.data.DjiSecrets
import com.reaream.app.data.model.DjiSettings
import com.reaream.app.dji.DjiCameraController
import com.reaream.app.dji.DjiChoices
import com.reaream.app.dji.DjiImageStabilization
import com.reaream.app.dji.DjiPermissions
import com.reaream.app.dji.DjiStartRequest
import com.reaream.app.dji.DjiState
import com.reaream.app.dji.DjiVideoCodec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.Locale

class MainViewModel internal constructor(
    application: Application,
    private val settingsRepo: SettingsRepository,
) : AndroidViewModel(application) {

    constructor(application: Application) : this(application, SettingsRepository(application))

    val streamingEngine = StreamingEngine()
    val chatManager = ChatManager()
    val locationProvider = LocationProvider(application)
    val mapTileProvider = MapTileProvider()
    val audioCapture = AudioCapture { data, timestamp, inputLevel, outputLevel ->
        streamingEngine.onAudioData(data, timestamp, inputLevel, outputLevel)
    }

    /** Receives RTMP from any device that can publish it (action cam, another app) on the phone's hotspot or Wi-Fi. */
    private val rtmpIngest = RtmpIngestController(
        videoSink = object : IngestVideoSink {
            override fun acquireIngestSurface(width: Int, height: Int) =
                streamingEngine.glPipeline.prepareExternalSurface(width, height)

            override fun onIngestSourceSize(width: Int, height: Int) =
                streamingEngine.glPipeline.updateSourceSize(width, height)

            override fun renderHeldFrame() = streamingEngine.glPipeline.renderHeldFrame()
        },
        onPcm = audioCapture::pushExternalPcm,
        addressProvider = {
            systemInterfaceAddresses(application.getSystemService(android.net.ConnectivityManager::class.java))
        },
    )
    val rtmpIngestStatus: StateFlow<RtmpIngestStatus> = rtmpIngest.status

    // Server start/stop binds sockets and joins threads: keep it off the main thread, in order.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val ingestDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** Tells a DJI camera over Bluetooth to stream to the receive server. */
    val djiController = DjiCameraController(application)
    private val djiSecrets by lazy { DjiSecrets(application) }
    private var djiStartedSsid: String? = null

    val youtubeAuthManager = YouTubeAuthManager(application)
    val youtubeApiClient = YouTubeApiClient(youtubeAuthManager)

    // YouTube broadcast ID for the current session (to end broadcast on stop)
    private val _youtubeBroadcastId = MutableStateFlow<String?>(null)
    val youtubeBroadcastId: StateFlow<String?> = _youtubeBroadcastId.asStateFlow()
    private var currentYoutubeBroadcastId: String?
        get() = _youtubeBroadcastId.value
        set(value) { _youtubeBroadcastId.value = value }
    // Counts YouTube starts, so a broadcast end that finishes late leaves a newer start alone even on the same id.
    private var youtubeSession = 0
    /** Audio capture, chat and the foreground service run for the stream: from before it connects until it stops. */
    private var streamingResourcesActive = false
    private var lastObservedSelectedStreamConfig: StreamConfig? = null

    private val _youtubeLiveUrl = MutableStateFlow<String?>(null)
    val youtubeLiveUrl: StateFlow<String?> = _youtubeLiveUrl.asStateFlow()

    // Broadcast picker dialog state
    data class BroadcastPickerState(
        val isLoading: Boolean = false,
        val isVisible: Boolean = false,
        val broadcasts: List<YouTubeApiClient.BroadcastInfo> = emptyList(),
        val config: StreamConfig? = null,
        /** Why the picker came back, shown inside it: an error behind the dialog would not be seen. */
        val notice: String? = null,
    )
    private val _broadcastPicker = MutableStateFlow(BroadcastPickerState())
    val broadcastPicker: StateFlow<BroadcastPickerState> = _broadcastPicker.asStateFlow()

    private val _youtubeSetupError = MutableStateFlow<String?>(null)
    val youtubeSetupError: StateFlow<String?> = _youtubeSetupError.asStateFlow()

    // Held until a screen collects it: the redirect can arrive before the screen that started the sign-in is back.
    private val pendingOAuthCallback = MutableStateFlow<Uri?>(null)

    /** The browser's OAuth redirect, delivered once. */
    val oauthCallback: SharedFlow<Uri> = pendingOAuthCallback
        .filterNotNull()
        .onEach { pendingOAuthCallback.compareAndSet(it, null) }
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed())

    fun clearYoutubeSetupError() {
        _youtubeSetupError.value = null
    }

    fun handleOAuthCallback(uri: Uri) {
        pendingOAuthCallback.value = uri
    }

    val settings: StateFlow<AppSettings> = settingsRepo.settings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())

    val streamState: StateFlow<StreamingEngine.StreamState> = streamingEngine.state

    private val _torchEnabled = MutableStateFlow(false)
    val torchEnabled: StateFlow<Boolean> = _torchEnabled.asStateFlow()

    private val _screenBlackoutEnabled = MutableStateFlow(false)
    val screenBlackoutEnabled: StateFlow<Boolean> = _screenBlackoutEnabled.asStateFlow()

    private var thermalStatusListener: PowerManager.OnThermalStatusChangedListener? = null

    init {
        rememberDjiSsidOnceStreaming()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val powerManager = application.getSystemService(PowerManager::class.java)
            val listener = PowerManager.OnThermalStatusChangedListener { streamingEngine.deviceThermalStatus = it }
            streamingEngine.deviceThermalStatus = powerManager.currentThermalStatus
            powerManager.addThermalStatusListener(application.mainExecutor, listener)
            thermalStatusListener = listener
        }

        // Sync widget settings and location data to streaming engine
        viewModelScope.launch {
            settings.collect { s ->
                streamingEngine.widgetSettingsRef.set(s.widgets)
                audioCapture.isMuted = s.audio.muted
                audioCapture.gain = s.audio.gain
                audioCapture.inputMode = s.audio.inputMode
                audioCapture.toneFrequencyHz = s.audio.toneFrequencyHz
                applyIngestSettings(s)

                val selectedStream = s.streams.getOrNull(s.selectedStreamIndex)
                if (selectedStream != null && selectedStream != lastObservedSelectedStreamConfig) {
                    lastObservedSelectedStreamConfig = selectedStream
                    if (streamState.value.isStreaming || streamState.value.isConnecting) {
                        streamingEngine.updateLiveStreamConfig(buildLiveStreamConfig(selectedStream))
                    }
                }

                // Start/stop location updates based on widget config
                if (s.widgets.locationWidget.enabled || s.widgets.speedWidget.enabled || s.widgets.mapWidget.enabled) {
                    locationProvider.startUpdates()
                } else {
                    locationProvider.stopUpdates()
                }

                // Re-fetch map when zoom, marker or size settings change
                val loc = locationProvider.location.value
                if (loc != null && s.widgets.mapWidget.enabled) {
                    requestMap(loc, s.widgets.mapWidget)
                }
            }
        }
        viewModelScope.launch {
            locationProvider.location.collect { loc ->
                streamingEngine.widgetRenderer.currentLocation.set(loc)
                if (loc != null) {
                    // The widgets in effect, not the saved ones: a layout edit previews its zoom here.
                    requestMap(loc, streamingEngine.widgetSettingsRef.get().mapWidget)
                }
            }
        }
        viewModelScope.launch {
            mapTileProvider.mapBitmap.collect { bmp ->
                streamingEngine.widgetRenderer.currentMapBitmap.set(bmp)
            }
        }
        viewModelScope.launch {
            locationProvider.speedKmh.collect { speed ->
                streamingEngine.widgetRenderer.currentSpeedKmh.set(speed)
            }
        }
        viewModelScope.launch {
            locationProvider.address.collect { addr ->
                streamingEngine.widgetRenderer.currentAddress.set(addr)
            }
        }
        viewModelScope.launch {
            streamingEngine.state.collect { state ->
                updateStreamingNotification(state)
                if (!state.isStreaming && !state.isConnecting && streamingResourcesActive) {
                    stopStreamingResources()
                }
                if (!state.isStreaming && !state.isConnecting && _screenBlackoutEnabled.value) {
                    _screenBlackoutEnabled.value = false
                }
            }
        }
    }

    private val _screenStack = mutableListOf<Screen>(Screen.Stream)
    private val _currentScreen = MutableStateFlow<Screen>(Screen.Stream)
    val currentScreen: StateFlow<Screen> = _currentScreen.asStateFlow()

    // Stop confirmation dialog state (shown for YouTube OAuth streams)
    private val _stopConfirmVisible = MutableStateFlow(false)
    val stopConfirmVisible: StateFlow<Boolean> = _stopConfirmVisible.asStateFlow()

    fun toggleStreaming() {
        val state = streamState.value
        // The one trace of a tap that starts nothing: without it a lost tap and an ignored one look alike.
        Log.i(TAG, "Go Live tapped: streaming=${state.isStreaming} connecting=${state.isConnecting} startPending=${_startPending.value}")
        if (state.isStreaming || state.isConnecting) {
            if (currentYoutubeBroadcastId != null) {
                _stopConfirmVisible.value = true
            } else {
                stopStreaming(endBroadcast = false)
            }
        } else if (!_startPending.value) {
            // A second tap during the YouTube setup would run it twice and could create a second broadcast.
            startStreaming()
        }
    }

    fun dismissStopConfirm() {
        _stopConfirmVisible.value = false
    }

    fun confirmStop(endBroadcast: Boolean) {
        _stopConfirmVisible.value = false
        stopStreaming(endBroadcast = endBroadcast)
    }

    private fun startStreaming() {
        val config = settings.value.currentStream

        if (config.authType == AuthType.YOUTUBE_OAUTH) {
            startYouTubeOAuthStreaming(config)
            return
        }

        // Validate URL before starting anything
        if (config.url.isBlank()) {
            streamingEngine.startStreaming(config) // Will set error state
            return
        }

        startStreamingWithConfig(config)
    }

    private var lastListedBroadcasts: List<YouTubeApiClient.BroadcastInfo> = emptyList()

    /** True from the Go Live tap until the YouTube setup has started the stream or given up. */
    private val _startPending = MutableStateFlow(false)
    val startPending: StateFlow<Boolean> = _startPending.asStateFlow()

    private fun startYouTubeOAuthStreaming(config: StreamConfig) {
        _startPending.value = true
        viewModelScope.launch {
            _youtubeSetupError.value = null
            _broadcastPicker.value = BroadcastPickerState(isLoading = true, isVisible = true, config = config)

            // Fetch existing broadcasts (upcoming + live)
            val upcoming = youtubeApiClient.listBroadcasts("upcoming")
                .onFailure { Log.w(TAG, "Listing upcoming broadcasts failed: ${it.message}") }.getOrDefault(emptyList())
            val live = youtubeApiClient.listBroadcasts("active")
                .onFailure { Log.w(TAG, "Listing live broadcasts failed: ${it.message}") }.getOrDefault(emptyList())
            val all = live + upcoming
            lastListedBroadcasts = all
            Log.i(TAG, "Broadcasts listed: live=${live.size} upcoming=${upcoming.size}")

            // The broadcast chosen in the wizard starts without asking again while YouTube still lists it.
            // The picker's buttons work while the list loads; a choice made there must not be overridden.
            if (!_broadcastPicker.value.isLoading) return@launch
            savedBroadcastIdIfListed(config.youtubeBroadcastId, all)?.let { savedId ->
                _broadcastPicker.value = BroadcastPickerState(config = config)
                startWithBroadcast(savedId)
                return@launch
            }

            _broadcastPicker.value = BroadcastPickerState(
                isVisible = true,
                broadcasts = all,
                config = config,
            )
        }
    }

    fun dismissBroadcastPicker() {
        Log.i(TAG, "Broadcast picker closed without a start")
        _broadcastPicker.value = BroadcastPickerState()
        _startPending.value = false
    }

    fun startWithBroadcast(existingBroadcastId: String?) {
        val config = _broadcastPicker.value.config ?: run {
            Log.w(TAG, "Broadcast chosen with no picker open")
            return
        }
        _broadcastPicker.value = BroadcastPickerState()

        viewModelScope.launch {
            _youtubeSetupError.value = null
            Log.d(TAG, "Starting YouTube OAuth streaming, existingBroadcast=$existingBroadcastId")

            val resolutionStr = com.reaream.app.data.youtubeResolution(config.resolution)

            val title = config.youtubeBroadcastTitle.ifBlank { "Live Stream" }

            val result = youtubeApiClient.setupAndGetIngestion(
                title = title,
                privacyStatus = config.youtubePrivacy.apiValue,
                resolution = resolutionStr,
                fps = config.fps,
                existingBroadcastId = existingBroadcastId,
                latencyPreference = config.youtubeLatency.apiValue,
                enableAutoStart = config.youtubeAutoStart,
                enableAutoStop = config.youtubeAutoStop,
            )

            result.onSuccess { (broadcastId, ingestion) ->
                Log.d(TAG, "YouTube setup success: broadcastId=$broadcastId, rtmpUrl=${ingestion.rtmpUrl}")
                val previousBroadcastId = currentYoutubeBroadcastId
                val previousLiveUrl = _youtubeLiveUrl.value
                currentYoutubeBroadcastId = broadcastId
                _youtubeLiveUrl.value = "https://youtube.com/watch?v=$broadcastId"
                val oauthConfig = config.copy(
                    url = ingestion.rtmpUrl,
                    streamKey = ingestion.streamKey,
                )
                try {
                    if (startStreamingWithConfig(oauthConfig)) {
                        // Only a start that went ahead outdates an end still in flight.
                        youtubeSession++
                    } else {
                        // A paused session from before this start is still there to resume or end.
                        currentYoutubeBroadcastId = previousBroadcastId
                        _youtubeLiveUrl.value = previousLiveUrl
                        // A broadcast made for this start would stay on the account unused.
                        if (existingBroadcastId == null) {
                            youtubeApiClient.deleteBroadcast(broadcastId)
                                .onFailure { Log.w(TAG, "Unused broadcast $broadcastId left: ${it.message}") }
                            youtubeApiClient.deleteStream(ingestion.streamId)
                                .onFailure { Log.w(TAG, "Unused stream left: ${it.message}") }
                        }
                    }
                } finally {
                    _startPending.value = false
                }
            }.onFailure { error ->
                Log.e(TAG, "YouTube setup failed", error)
                if (error is BroadcastNotUsableException && existingBroadcastId != null) {
                    // A saved broadcast would fail the same way on every start: forget it and ask again.
                    settingsRepo.update { it.copy(streams = withoutSavedBroadcast(it.streams, existingBroadcastId)) }
                    lastListedBroadcasts = lastListedBroadcasts.filterNot { it.id == existingBroadcastId }
                    _broadcastPicker.value = BroadcastPickerState(
                        isVisible = true,
                        broadcasts = lastListedBroadcasts,
                        config = config.copy(youtubeBroadcastId = ""),
                        notice = "選んだ配信枠にはストリームが紐づいていないため使えません。別の配信枠を選ぶか、新規作成してください。",
                    )
                } else {
                    _youtubeSetupError.value = error.message ?: "YouTube 配信のセットアップに失敗しました"
                    _startPending.value = false
                }
            }
        }
    }

    /** False when the start was refused before the engine was asked to connect. */
    private fun startStreamingWithConfig(config: StreamConfig): Boolean {
        // Clear any stale YouTube broadcast ID when starting a non-OAuth stream,
        // to avoid the stop confirmation dialog appearing for unrelated sessions.
        if (config.authType != AuthType.YOUTUBE_OAUTH) {
            currentYoutubeBroadcastId = null
            _youtubeLiveUrl.value = null
        }

        config.startValidationError()?.let { error ->
            Log.w(TAG, "Start refused: $error")
            streamingEngine.showError(error)
            return false
        }

        val context = getApplication<Application>()

        // Stereo whenever RTMP receive may feed the audio, so a stereo source stays stereo and
        // switching the audio source mid-stream keeps one channel layout. Otherwise mono.
        val receiving = settings.value.camera.videoSource == VideoSourceMode.RTMP_RECEIVE ||
            settings.value.audio.inputMode == AudioInputMode.RTMP_RECEIVE
        val audioChannels = if (receiving) 2 else 1
        audioCapture.outputChannels = audioChannels
        streamingEngine.audioChannelCount = audioChannels

        // Start audio capture
        audioCapture.isMuted = settings.value.audio.muted
        audioCapture.gain = settings.value.audio.gain
        audioCapture.inputMode = settings.value.audio.inputMode
        audioCapture.toneFrequencyHz = settings.value.audio.toneFrequencyHz
        if (!audioCapture.start(context)) {
            Log.w(TAG, "Start refused: audio input did not start (mode=${audioCapture.inputMode})")
            streamingEngine.showError("音声入力の初期化に失敗したため、配信を開始できません。")
            return false
        }

        if (!startStreamingService(context)) {
            audioCapture.stop()
            streamingEngine.showError("アプリがバックグラウンドに移ったため、配信を開始できませんでした。アプリを開いた状態で、もう一度配信を開始してください。")
            return false
        }
        streamingResourcesActive = true
        lastNotificationText = null

        // Connect chat
        twitchChatChannel(settings.value.chat)?.let(chatManager::connectTwitch)

        // Start streaming
        streamingEngine.startStreaming(config)
        return true
    }

    private fun stopStreaming(endBroadcast: Boolean) {
        val context = getApplication<Application>()

        streamingEngine.stopStreaming()
        stopStreamingResources(context)

        val broadcastId = currentYoutubeBroadcastId
        if (broadcastId != null) {
            if (endBroadcast) {
                val session = youtubeSession
                val account = youtubeAuthManager.account.value
                viewModelScope.launch {
                    val result = youtubeApiClient.transitionBroadcast(broadcastId, "complete")
                    // A start made while this call was in flight keeps its id and URL.
                    if (youtubeSession != session) return@launch
                    result.onSuccess {
                        currentYoutubeBroadcastId = null
                        _youtubeLiveUrl.value = null
                    }.onFailure { error ->
                        Log.w(TAG, "Ending broadcast $broadcastId failed: ${error.message}")
                        val looked = youtubeApiClient.broadcastStatus(broadcastId)
                        if (youtubeSession != session) return@launch
                        // Another account does not see the broadcast at all, which would read as deleted.
                        val status = if (youtubeAuthManager.account.value == account) looked
                            else Result.failure(IllegalStateException("account switched"))
                        val message = endFailureMessage(status, error)
                        if (message == null) {
                            currentYoutubeBroadcastId = null
                            _youtubeLiveUrl.value = null
                        } else {
                            // The id stays, so the picker and the broadcast list can still act on it.
                            _youtubeSetupError.value = message
                        }
                    }
                }
            }
            // If not ending, keep broadcastId so user can reconnect via the picker
        }

    }

    /** The broadcast list ended [broadcastId]: a paused session on it has nothing left to end or resume. */
    fun onBroadcastEndedFromList(broadcastId: String) {
        if (currentYoutubeBroadcastId == broadcastId) {
            currentYoutubeBroadcastId = null
            _youtubeLiveUrl.value = null
        }
    }

    /** The broadcast list deleted [broadcastId]: streams that saved it would fail on every start. */
    fun onBroadcastDeletedFromList(broadcastId: String) {
        onBroadcastEndedFromList(broadcastId)
        viewModelScope.launch {
            settingsRepo.update { it.copy(streams = withoutSavedBroadcast(it.streams, broadcastId)) }
        }
    }

    /** False when the system refuses the service. */
    private fun startStreamingService(context: Application): Boolean {
        val intent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_START
        }
        return try {
            context.startForegroundService(intent)
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException (Android 12+): the app went to the background during setup.
            Log.w(TAG, "Start refused: foreground service not allowed", e)
            false
        }
    }

    private fun stopStreamingResources(context: Application = getApplication()) {
        if (!streamingResourcesActive) return
        streamingResourcesActive = false
        audioCapture.stop()
        chatManager.disconnect()

        val intent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_STOP
        }
        context.startService(intent)
    }

    fun toggleMute() {
        viewModelScope.launch {
            // The settings collector in init applies the new value to audioCapture.
            settingsRepo.update { it.copy(audio = it.audio.copy(muted = !it.audio.muted)) }
        }
    }

    fun toggleTorch() {
        _torchEnabled.value = !_torchEnabled.value
    }

    fun toggleThermalMitigation() {
        streamingEngine.toggleThermalMitigation()
    }

    fun toggleScreenBlackout() {
        _screenBlackoutEnabled.value = !_screenBlackoutEnabled.value
    }

    fun switchCamera() {
        // The other camera starts with its light off (the front one has none), so the button must agree.
        _torchEnabled.value = false
        viewModelScope.launch {
            settingsRepo.update {
                it.copy(camera = it.camera.copy(useFrontCamera = !it.camera.useFrontCamera))
            }
        }
    }

    fun toggleAudioSource() {
        viewModelScope.launch {
            val next = settingsRepo.update {
                val next = when (it.audio.inputMode) {
                    AudioInputMode.MICROPHONE -> AudioInputMode.TEST_TONE
                    AudioInputMode.TEST_TONE -> AudioInputMode.RTMP_RECEIVE
                    AudioInputMode.RTMP_RECEIVE -> AudioInputMode.MICROPHONE
                }
                it.copy(audio = it.audio.copy(inputMode = next))
            }.audio.inputMode
            audioCapture.inputMode = next
            if (streamingResourcesActive) {
                restartAudioCaptureForStreaming()
            }
        }
    }

    fun cycleVideoBitrate() {
        updateSelectedStream { stream ->
            val next = cyclePreset(stream.videoBitrate, VIDEO_BITRATE_PRESETS_KBPS)
            stream.copy(videoBitrate = next)
        }
    }

    fun cycleAudioBitrate() {
        updateSelectedStream { stream ->
            val next = cyclePreset(stream.audioBitrate, AUDIO_BITRATE_PRESETS_KBPS)
            stream.copy(audioBitrate = next)
        }
    }

    fun setVideoBitrate(videoBitrateKbps: Int) {
        updateSelectedStream { stream -> stream.copy(videoBitrate = videoBitrateKbps) }
    }

    fun setAudioBitrate(audioBitrateKbps: Int) {
        updateSelectedStream { stream -> stream.copy(audioBitrate = audioBitrateKbps) }
    }

    fun setAudioInputMode(mode: AudioInputMode) {
        viewModelScope.launch {
            settingsRepo.update { it.copy(audio = it.audio.copy(inputMode = mode)) }
            audioCapture.inputMode = mode
            if (streamingResourcesActive) {
                restartAudioCaptureForStreaming()
            }
        }
    }

    fun setAudioGain(gain: Float) {
        val clamped = gain.coerceIn(0f, 4f)
        viewModelScope.launch {
            settingsRepo.update { it.copy(audio = it.audio.copy(gain = clamped)) }
            audioCapture.gain = clamped
        }
    }

    fun navigate(screen: Screen) {
        if (screen != _currentScreen.value) {
            _screenStack.add(_currentScreen.value)
            _currentScreen.value = screen
        }
    }

    fun navigateBack(): Boolean {
        if (_screenStack.isNotEmpty()) {
            _currentScreen.value = _screenStack.removeAt(_screenStack.lastIndex)
            return true
        }
        return false
    }

    fun updateStream(index: Int, config: StreamConfig) {
        viewModelScope.launch {
            val shouldApplyLive = index == settings.value.selectedStreamIndex && streamState.value.isStreaming
            settingsRepo.update {
                val streams = it.streams.toMutableList()
                if (index < streams.size) {
                    streams[index] = config
                } else {
                    streams.add(config)
                }
                it.copy(streams = streams)
            }

            if (shouldApplyLive) {
                val liveConfig = buildLiveStreamConfig(config)
                streamingEngine.updateLiveStreamConfig(liveConfig)
            }
        }
    }

    private val isLive: Boolean
        get() = streamState.value.isStreaming || streamState.value.isConnecting || _startPending.value

    fun selectStream(index: Int) {
        // The running stream reads the selected stream; another one must not take its place mid-stream.
        if (isLive && index != settings.value.selectedStreamIndex) return
        viewModelScope.launch {
            settingsRepo.update { it.copy(selectedStreamIndex = index) }
        }
    }

    fun addStream() {
        viewModelScope.launch {
            settingsRepo.update {
                it.copy(streams = it.streams + StreamConfig(name = "Stream ${it.streams.size + 1}"))
            }
        }
    }

    fun addStreamFromWizard(config: StreamConfig) {
        val keepSelection = isLive
        viewModelScope.launch {
            settingsRepo.update {
                val newStreams = it.streams + config
                it.copy(
                    streams = newStreams,
                    selectedStreamIndex = if (keepSelection) it.selectedStreamIndex else newStreams.size - 1,
                )
            }
        }
    }

    fun deleteStream(index: Int) {
        if (isLive && index == settings.value.selectedStreamIndex) return
        viewModelScope.launch {
            settingsRepo.update {
                if (it.streams.size <= 1) return@update it
                val streams = it.streams.toMutableList()
                streams.removeAt(index)
                val selectedIndex = selectedIndexAfterDelete(it.selectedStreamIndex, index, streams.size)
                it.copy(streams = streams, selectedStreamIndex = selectedIndex)
            }
        }
    }

    fun updateCameraSettings(camera: CameraSettings) {
        viewModelScope.launch {
            val previousAudioMode = settings.value.audio.inputMode
            val audioMode = audioModeAfterVideoSourceChange(
                previousSource = settings.value.camera.videoSource,
                newSource = camera.videoSource,
                currentAudioMode = previousAudioMode,
            )
            settingsRepo.update {
                it.copy(camera = camera, audio = it.audio.copy(inputMode = audioMode))
            }
            if (audioMode != previousAudioMode) {
                audioCapture.inputMode = audioMode
                if (streamingResourcesActive) {
                    restartAudioCaptureForStreaming()
                }
            }
        }
    }

    private fun applyIngestSettings(s: AppSettings) {
        val videoFromRtmp = s.camera.videoSource == VideoSourceMode.RTMP_RECEIVE
        val audioFromRtmp = s.audio.inputMode == AudioInputMode.RTMP_RECEIVE
        if (videoFromRtmp) {
            // The stream screen keeps the camera bound while live; stop it so it does not run behind the RTMP picture.
            val provider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(getApplication<Application>())
            provider.addListener(
                { try { provider.get().unbindAll() } catch (_: Exception) {} },
                androidx.core.content.ContextCompat.getMainExecutor(getApplication()),
            )
        }
        streamingEngine.glPipeline.setExternalSourceMode(videoFromRtmp)
        streamingEngine.onVideoSourceChanged(videoFromRtmp)
        val port = s.camera.rtmpReceivePort
        viewModelScope.launch(ingestDispatcher) {
            if (videoFromRtmp || audioFromRtmp) {
                rtmpIngest.start(port, decodeVideo = videoFromRtmp, decodeAudio = audioFromRtmp)
            } else if (rtmpIngest.isRunning) {
                rtmpIngest.stop()
            }
        }
    }

    fun updateAudioSettings(edit: (AudioSettings) -> AudioSettings) {
        viewModelScope.launch {
            lateinit var previous: AudioSettings
            val updated = settingsRepo.update {
                previous = it.audio
                it.copy(audio = edit(it.audio))
            }.audio

            audioCapture.isMuted = updated.muted
            audioCapture.gain = updated.gain
            audioCapture.inputMode = updated.inputMode
            audioCapture.toneFrequencyHz = updated.toneFrequencyHz

            if (streamingResourcesActive && previous.inputMode != updated.inputMode) {
                restartAudioCaptureForStreaming()
            }
        }
    }

    fun updateDisplaySettings(display: DisplaySettings) {
        viewModelScope.launch {
            settingsRepo.update { it.copy(display = display) }
        }
    }

    fun updateChatSettings(chat: ChatSettings) {
        viewModelScope.launch {
            lateinit var previous: ChatSettings
            val saved = settingsRepo.update {
                previous = it.chat
                it.copy(chat = chat)
            }.chat
            if (!streamingResourcesActive) return@launch
            val channel = twitchChatChannel(saved)
            if (channel == twitchChatChannel(previous)) return@launch
            if (channel == null) chatManager.disconnect() else chatManager.connectTwitch(channel)
        }
    }

    fun updateDjiSettings(transform: (DjiSettings) -> DjiSettings) {
        viewModelScope.launch {
            settingsRepo.update { it.copy(dji = transform(it.dji)) }
        }
    }

    fun djiWifiPassword(ssid: String): String = djiSecrets.wifiPassword(ssid)

    /**
     * Has the DJI camera join [wifiSsid] and stream to [rtmpUrl], one of the receive server's URLs.
     * The network comes from the screen: the field may not have saved it yet.
     */
    fun startDjiCamera(rtmpUrl: String, wifiSsid: String, wifiPassword: String) {
        val s = settings.value
        val address = s.dji.deviceAddress
        if (s.camera.videoSource != VideoSourceMode.RTMP_RECEIVE || address == null) {
            Log.w(TAG, "DJI start refused: source ${s.camera.videoSource}, camera chosen ${address != null}")
            return
        }
        val request = djiStartRequest(s.dji.copy(wifiSsid = wifiSsid), wifiPassword, rtmpUrl)
        // Settings the camera cannot take are not kept, or the main screen's button would repeat the refusal.
        val accepted = request.problem() == null
        val url = if (accepted) rtmpUrl else s.dji.lastRtmpUrl
        if (wifiSsid != s.dji.wifiSsid || url != s.dji.lastRtmpUrl) {
            updateDjiSettings { it.copy(wifiSsid = wifiSsid, lastRtmpUrl = url) }
        }
        if (accepted) djiSecrets.setWifiPassword(wifiSsid, wifiPassword)
        djiStartedSsid = wifiSsid
        djiController.start(address, request)
    }

    private fun rememberDjiSsidOnceStreaming() {
        viewModelScope.launch {
            djiController.status.map { it.state == DjiState.STREAMING }.distinctUntilChanged().collect { streaming ->
                val ssid = djiStartedSsid
                if (streaming && ssid != null) {
                    settingsRepo.update { it.copy(dji = it.dji.withRecentWifiSsid(ssid)) }
                }
            }
        }
    }

    fun stopDjiCamera() = djiController.stop()

    /**
     * Has the DJI camera stream again with the saved settings, for when its stream dropped.
     * Opens the DJI camera screen when something it needs is missing there.
     */
    fun restartDjiCamera() {
        val dji = settings.value.dji
        val urls = rtmpIngestStatus.value.urls
        val url = dji.lastRtmpUrl?.takeIf { it in urls } ?: urls.firstOrNull()
        val password = djiSecrets.wifiPassword(dji.wifiSsid)
        if (url == null || dji.wifiSsid.isEmpty() || password.isEmpty() ||
            !DjiPermissions.granted(getApplication())
        ) {
            navigate(Screen.DjiCamera)
            return
        }
        startDjiCamera(url, dji.wifiSsid, password)
    }

    fun updateWidgetSettings(widgets: WidgetSettings) {
        viewModelScope.launch {
            settingsRepo.update { it.copy(widgets = widgets) }
        }
    }

    fun previewWidgetSettings(widgets: WidgetSettings) {
        streamingEngine.widgetSettingsRef.set(widgets)
        val loc = locationProvider.location.value
        if (loc != null && widgets.mapWidget.enabled) {
            requestMap(loc, widgets.mapWidget)
        }
    }

    /** Sets the density widgets are drawn at in the stream; the map is composed again at the new pixel size. */
    fun setWidgetDensity(density: Float) {
        streamingEngine.widgetRenderer.screenDensity = density
        val loc = locationProvider.location.value
        val mapConfig = streamingEngine.widgetSettingsRef.get().mapWidget
        if (loc != null && mapConfig.enabled) requestMap(loc, mapConfig)
    }

    private fun requestMap(location: Location, mapConfig: MapWidgetConfig) {
        val sizePx = mapConfig.sizePx(streamingEngine.widgetRenderer.screenDensity)
        mapTileProvider.updateLocation(location, mapConfig.zoom, mapConfig.showMarker, sizePx)
    }

    override fun onCleared() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            thermalStatusListener?.let { getApplication<Application>().getSystemService(PowerManager::class.java).removeThermalStatusListener(it) }
        }
        super.onCleared()
        // While live the camera is bound to a lifecycle of its own, which the activity's end does not stop.
        val cameraProvider = androidx.camera.lifecycle.ProcessCameraProvider.getInstance(getApplication<Application>())
        cameraProvider.addListener(
            { try { cameraProvider.get().unbindAll() } catch (_: Exception) {} },
            androidx.core.content.ContextCompat.getMainExecutor(getApplication()),
        )
        stopStreamingResources()
        rtmpIngest.stop()
        djiController.stop()
        djiController.release()
        streamingEngine.release()
        audioCapture.release()
        chatManager.release()
        locationProvider.release()
        mapTileProvider.release()
    }

    private fun restartAudioCaptureForStreaming() {
        val context = getApplication<Application>()
        if (!audioCapture.start(context)) {
            streamingEngine.showError("音声入力の切り替えに失敗したため、配信を継続できません。")
            stopStreaming(endBroadcast = false)
        }
    }

    private fun updateSelectedStream(transform: (StreamConfig) -> StreamConfig) {
        viewModelScope.launch {
            val currentSettings = settings.value
            val currentIndex = currentSettings.selectedStreamIndex
            val currentStream = currentSettings.streams.getOrNull(currentIndex) ?: return@launch
            val updatedStream = transform(currentStream)
            settingsRepo.update {
                val streams = it.streams.toMutableList()
                if (currentIndex < streams.size) {
                    streams[currentIndex] = updatedStream
                }
                it.copy(streams = streams)
            }
            if (streamState.value.isStreaming || streamState.value.isConnecting) {
                streamingEngine.updateLiveStreamConfig(buildLiveStreamConfig(updatedStream))
            }
        }
    }

    private var lastNotificationText: String? = null

    private fun updateStreamingNotification(state: StreamingEngine.StreamState) {
        if (!streamingResourcesActive && !state.isStreaming && !state.isConnecting) return
        // Stream state changes many times a second (audio levels); the system drops notification updates past 5/s.
        val text = buildNotificationStatusText(state, settings.value)
        if (text == lastNotificationText) return
        lastNotificationText = text
        val context = getApplication<Application>()
        val intent = Intent(context, StreamingService::class.java).apply {
            action = StreamingService.ACTION_UPDATE_INFO
            putExtra(StreamingService.EXTRA_STATUS_TEXT, text)
        }
        context.startService(intent)
    }

    private fun buildLiveStreamConfig(savedConfig: StreamConfig): StreamConfig =
        liveStreamConfig(savedConfig, streamingEngine.getCurrentConfig())
}

/**
 * The config a running stream takes from an edited saved one: bitrates, adaptive quality and reconnect settings
 * follow the edit; the destination and everything the encoders and the connection were built with stay as started.
 */
internal fun liveStreamConfig(savedConfig: StreamConfig, active: StreamConfig?): StreamConfig {
    if (active == null) return savedConfig
    return savedConfig.copy(
        url = active.url,
        streamKey = active.streamKey,
        authType = active.authType,
        // A reconnect would otherwise open another protocol or announce another codec than the encoder's.
        protocol = active.protocol,
        srtLatency = active.srtLatency,
        resolution = active.resolution,
        fps = active.fps,
        videoCodec = active.videoCodec,
        youtubeChannelId = active.youtubeChannelId,
        youtubeChannelName = active.youtubeChannelName,
        youtubeBroadcastTitle = active.youtubeBroadcastTitle,
        youtubePrivacy = active.youtubePrivacy,
        youtubeLatency = active.youtubeLatency,
        youtubeAutoStart = active.youtubeAutoStart,
        youtubeAutoStop = active.youtubeAutoStop,
    )
}

private const val TAG = "MainViewModel"
private val VIDEO_BITRATE_PRESETS_KBPS = listOf(4000, 5000, 6000, 8000)
private val AUDIO_BITRATE_PRESETS_KBPS = listOf(96, 128, 160, 192)

private fun cyclePreset(currentValue: Int, presets: List<Int>): Int {
    if (presets.isEmpty()) return currentValue
    val currentIndex = presets.indexOf(currentValue).takeIf { it >= 0 }
        ?: presets.indices.minBy { kotlin.math.abs(presets[it] - currentValue) }
    return presets[(currentIndex + 1) % presets.size]
}

private fun buildNotificationStatusText(
    state: StreamingEngine.StreamState,
    settings: AppSettings,
): String {
    val source = when (settings.audio.inputMode) {
        AudioInputMode.MICROPHONE -> "Mic"
        AudioInputMode.TEST_TONE -> "Tone"
        AudioInputMode.RTMP_RECEIVE -> "RTMP"
    }
    return when {
        state.reconnectAttempt > 0 -> {
            val maxAttempts = state.reconnectMaxAttempts
                .takeIf { it > 0 }
                ?: settings.currentStream.autoReconnectAttempts.clampAutoReconnectAttempts()
            "Reconnecting (${state.reconnectAttempt}/$maxAttempts) | $source"
        }
        state.isConnecting -> "Connecting | $source"
        state.isStreaming -> {
            val fpsText = if (state.fps > 0) String.format(Locale.US, "%dfps", state.fps) else "--fps"
            val resolutionText = if (state.videoWidth > 0) {
                "${state.videoWidth}x${state.videoHeight}"
            } else {
                settings.currentStream.resolution.displayName
            }
            "${state.bitrateKbps}kbps | $fpsText | $resolutionText | $source"
        }
        else -> "Idle | $source"
    }
}

sealed class Screen {
    data object Stream : Screen()
    data object Settings : Screen()
    data object StreamSettings : Screen()
    data object CameraSettings : Screen()
    data object AudioSettings : Screen()
    data object DisplaySettings : Screen()
    data object ChatSettings : Screen()
    data class StreamEdit(val index: Int) : Screen()
    data object StreamWizard : Screen()
    data object WidgetSettings : Screen()
    data object YouTubeBroadcasts : Screen()
    data object DjiCamera : Screen()
    data object Licenses : Screen()
}

/** Settings the camera has no choice for are sent as Moblin sends them. */
internal fun djiStartRequest(dji: DjiSettings, wifiPassword: String, rtmpUrl: String) = DjiStartRequest(
    model = dji.model,
    wifiSsid = dji.wifiSsid,
    wifiPassword = wifiPassword,
    rtmpUrl = rtmpUrl,
    resolution = dji.resolution,
    fps = if (dji.model.hasFps) dji.fps else DjiChoices.DEFAULT_FPS,
    bitrateKbps = dji.bitrateKbps ?: DjiChoices.autoBitrateKbps(dji.resolution),
    videoCodec = if (dji.model.hasVideoCodec) dji.videoCodec else DjiVideoCodec.H265,
    imageStabilization = if (dji.model.hasImageStabilization) dji.imageStabilization else DjiImageStabilization.OFF,
)

/**
 * Switching the video source to RTMP also takes the audio from the camera stream when the
 * microphone was selected (and back), so the default setup needs one setting.
 * An explicitly chosen test tone is kept.
 */
internal fun audioModeAfterVideoSourceChange(
    previousSource: VideoSourceMode,
    newSource: VideoSourceMode,
    currentAudioMode: AudioInputMode,
): AudioInputMode = when {
    previousSource == newSource -> currentAudioMode
    newSource == VideoSourceMode.RTMP_RECEIVE && currentAudioMode == AudioInputMode.MICROPHONE ->
        AudioInputMode.RTMP_RECEIVE
    newSource == VideoSourceMode.CAMERA && currentAudioMode == AudioInputMode.RTMP_RECEIVE ->
        AudioInputMode.MICROPHONE
    else -> currentAudioMode
}

/** The Twitch channel whose chat a live stream shows, or null for none. */
internal fun twitchChatChannel(chat: ChatSettings): String? =
    chat.twitchChannelName.trim().takeIf { chat.enabled && it.isNotEmpty() }

/**
 * What to tell the user when ending a broadcast failed, given its status looked up afterwards;
 * null when it has ended anyway (or is gone), so there is nothing left to do.
 */
internal fun endFailureMessage(status: Result<String?>, error: Throwable): String? {
    val lifeCycle = status.getOrElse {
        return "YouTube の配信枠を終了できませんでした。Settings > YouTube 配信枠で状態を確認してください。（${error.message}）"
    }
    return when (lifeCycle) {
        null, "complete", "revoked" -> null
        "live", "liveStarting" -> "YouTube の配信枠を終了できませんでした。枠は終了されずに残っています。" +
            "Settings > YouTube 配信枠から終了してください。（${error.message}）"
        else -> "YouTube の配信枠はライブ配信中になっていないため、終了できませんでした。" +
            "不要なら Settings > YouTube 配信枠から削除してください。"
    }
}

/** Selected index after removing [deletedIndex], so the selection stays on the same stream. */
internal fun selectedIndexAfterDelete(selectedIndex: Int, deletedIndex: Int, remainingCount: Int): Int {
    val shifted = if (deletedIndex < selectedIndex) selectedIndex - 1 else selectedIndex
    return shifted.coerceIn(0, (remainingCount - 1).coerceAtLeast(0))
}
