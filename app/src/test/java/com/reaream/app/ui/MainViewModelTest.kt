package com.reaream.app.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import androidx.lifecycle.viewModelScope
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.reaream.app.data.YouTubeApiClient
import com.reaream.app.data.model.AuthType
import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.AudioSettings
import com.reaream.app.data.model.StreamConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [MainViewModelTest.NoThermalService::class])
class MainViewModelTest {

    /** Off-device there is no thermal service to register the view model's listener with. */
    @Implements(PowerManager::class)
    class NoThermalService : ShadowPowerManager() {
        @Implementation
        fun addThermalStatusListener(executor: Executor, listener: PowerManager.OnThermalStatusChangedListener) = Unit
    }

    @get:Rule val tempDir = TemporaryFolder()

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var settingsStore: TestSettingsStore
    private lateinit var viewModel: MainViewModel

    @Before
    fun setUp() {
        // The keystore behind the token store does not exist off-device.
        mockkConstructor(MasterKey.Builder::class)
        every { anyConstructed<MasterKey.Builder>().setKeyScheme(any()) } answers { self as MasterKey.Builder }
        every { anyConstructed<MasterKey.Builder>().build() } returns mockk()
        mockkStatic(EncryptedSharedPreferences::class)
        every {
            EncryptedSharedPreferences.create(any<Context>(), any(), any<MasterKey>(), any(), any())
        } returns app.getSharedPreferences("plain_auth", Context.MODE_PRIVATE)

        settingsStore = TestSettingsStore(tempDir.root)
        viewModel = MainViewModel(app, settingsStore.repository)
        await { viewModel.settings.value == AppSettings() }
    }

    @After
    fun tearDown() {
        try {
            if (::viewModel.isInitialized) clearViewModel(viewModel)
        } finally {
            if (::settingsStore.isInitialized) settingsStore.close()
            unmockkAll()
        }
    }

    @Test
    fun `an OAuth redirect that arrives before any screen listens is delivered once`() {
        val uri = Uri.parse("com.example:/?code=dummy")
        viewModel.handleOAuthCallback(uri)
        pause()

        val first = collectOAuthCallbacks()
        await { first.received.isNotEmpty() }
        first.stop()
        val second = collectOAuthCallbacks()
        pause()
        second.stop()

        assertEquals(listOf(uri), first.received)
        assertEquals(emptyList<Uri>(), second.received)
    }

    @Test
    fun `two audio edits sent before either is saved both stay`() {
        viewModel.updateAudioSettings { it.copy(muted = true) }
        viewModel.updateAudioSettings { it.copy(gain = 2f) }

        await { viewModel.settings.value.audio == AudioSettings(muted = true, gain = 2f) }
    }

    @Test
    fun `a foreground service refused in the background stops the start with an error`() {
        val backgroundApp = startInBackground(StreamConfig(url = UNREACHABLE_RTMP_URL, streamKey = "dummy"))

        viewModel.toggleStreaming()
        await { viewModel.streamState.value.error != null }

        verify(exactly = 1) { backgroundApp.startForegroundService(any()) }
        val state = viewModel.streamState.value
        assertFalse(state.isConnecting || state.isStreaming)
        assertTrue(state.error.orEmpty().contains("バックグラウンド"))
    }

    @Test
    fun `a broadcast that YouTube does not end keeps its id and says so`() {
        startYouTubeBroadcast()
        coEvery { anyConstructed<YouTubeApiClient>().transitionBroadcast("b1", "complete") } returns
            Result.failure(Exception("refused"))
        coEvery { anyConstructed<YouTubeApiClient>().broadcastStatus("b1") } returns Result.success("live")

        viewModel.confirmStop(endBroadcast = true)
        await { viewModel.youtubeSetupError.value != null }

        assertEquals("b1", viewModel.youtubeBroadcastId.value)
    }

    @Test
    fun `a refused end of a broadcast YouTube already ended forgets it without an error`() {
        startYouTubeBroadcast()
        coEvery { anyConstructed<YouTubeApiClient>().transitionBroadcast("b1", "complete") } returns
            Result.failure(Exception("redundantTransition"))
        coEvery { anyConstructed<YouTubeApiClient>().broadcastStatus("b1") } returns Result.success("complete")

        viewModel.confirmStop(endBroadcast = true)
        await { viewModel.youtubeBroadcastId.value == null }

        assertEquals(null, viewModel.youtubeSetupError.value)
    }

    @Test
    fun `a start refused after a broadcast was made deletes it and keeps the paused one`() {
        startYouTubeBroadcast()
        viewModel.confirmStop(endBroadcast = false)
        awaitStopped()
        coEvery {
            anyConstructed<YouTubeApiClient>().setupAndGetIngestion(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.success("new1" to YouTubeApiClient.StreamIngestion(UNREACHABLE_RTMP_URL, "dummy", "s2"))
        coEvery { anyConstructed<YouTubeApiClient>().deleteBroadcast("new1") } returns Result.success(Unit)
        coEvery { anyConstructed<YouTubeApiClient>().deleteStream("s2") } returns Result.success(Unit)
        // Not listed, so the picker waits for a choice instead of starting b1 again.
        coEvery { anyConstructed<YouTubeApiClient>().listBroadcasts("upcoming") } returns Result.success(emptyList())
        refuseService = true

        viewModel.toggleStreaming()
        await { viewModel.broadcastPicker.value.let { it.isVisible && !it.isLoading } }
        viewModel.startWithBroadcast(null)
        await { !viewModel.startPending.value }

        coVerify(exactly = 1) { anyConstructed<YouTubeApiClient>().deleteBroadcast("new1") }
        coVerify(exactly = 1) { anyConstructed<YouTubeApiClient>().deleteStream("s2") }
        assertEquals("b1", viewModel.youtubeBroadcastId.value)
    }

    @Test
    fun `an ended broadcast is forgotten`() {
        startYouTubeBroadcast()
        coEvery { anyConstructed<YouTubeApiClient>().transitionBroadcast("b1", "complete") } returns Result.success(Unit)

        viewModel.confirmStop(endBroadcast = true)
        await { viewModel.youtubeBroadcastId.value == null }
    }

    @Test
    fun `an end that finishes after the same broadcast was started again leaves the new start alone`() {
        startYouTubeBroadcast()
        val ending = CompletableDeferred<Result<Unit>>()
        coEvery { anyConstructed<YouTubeApiClient>().transitionBroadcast("b1", "complete") } coAnswers { ending.await() }

        viewModel.confirmStop(endBroadcast = true)
        awaitStopped()
        viewModel.toggleStreaming()
        await { !viewModel.startPending.value }
        ending.complete(Result.success(Unit))
        pause()

        assertEquals("b1", viewModel.youtubeBroadcastId.value)
    }

    /** While true, the foreground service start is refused, as for an app in the background. */
    private var refuseService = false

    private fun startInBackground(stream: StreamConfig): Application {
        refuseService = true
        return recreateWith(stream)
    }

    private fun recreateWith(stream: StreamConfig): Application {
        val application = spyk(app)
        every { application.startForegroundService(any()) } answers {
            if (refuseService) throw IllegalStateException("not allowed") else callOriginal()
        }
        clearViewModel(viewModel)
        runBlocking {
            settingsStore.repository.update {
                AppSettings(streams = listOf(stream), audio = AudioSettings(inputMode = AudioInputMode.TEST_TONE))
            }
        }
        viewModel = MainViewModel(application, settingsStore.repository)
        await { viewModel.settings.value.audio.inputMode == AudioInputMode.TEST_TONE }
        return application
    }

    /** Starts the saved broadcast b1; the stream itself never connects. */
    private fun startYouTubeBroadcast() {
        mockkConstructor(YouTubeApiClient::class)
        coEvery { anyConstructed<YouTubeApiClient>().listBroadcasts("upcoming") } returns
            Result.success(listOf(YouTubeApiClient.BroadcastInfo("b1", "Prepared", "ready")))
        coEvery { anyConstructed<YouTubeApiClient>().listBroadcasts("active") } returns Result.success(emptyList())
        coEvery {
            anyConstructed<YouTubeApiClient>().setupAndGetIngestion(any(), any(), any(), any(), any(), any(), any(), any())
        } returns Result.success("b1" to YouTubeApiClient.StreamIngestion(UNREACHABLE_RTMP_URL, "dummy", "s1"))
        recreateWith(StreamConfig(authType = AuthType.YOUTUBE_OAUTH, youtubeBroadcastId = "b1"))

        viewModel.toggleStreaming()
        await { viewModel.youtubeBroadcastId.value == "b1" && !viewModel.startPending.value }
    }

    private class Collector(val received: MutableList<Uri>, val stop: () -> Unit)

    private fun collectOAuthCallbacks(): Collector {
        val received = mutableListOf<Uri>()
        val job = viewModel.viewModelScope.launch { viewModel.oauthCallback.collect { received += it } }
        return Collector(received) { job.cancel(); pause() }
    }

    /** Runs the main looper until [done]. */
    private fun await(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!done()) {
            if (System.currentTimeMillis() > deadline) {
                fail("timed out; settings=${viewModel.settings.value} stream=${viewModel.streamState.value}")
            }
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** The engine stops on its own scope; a Go Live tap before that would ask to stop instead. */
    private fun awaitStopped() = await { viewModel.streamState.value.let { !it.isStreaming && !it.isConnecting } }

    /** Long enough for something that should not happen to show up. */
    private fun pause() {
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    private companion object {
        // Port 1 on loopback refuses at once, without a DNS lookup.
        const val UNREACHABLE_RTMP_URL = "rtmp://127.0.0.1:1/live"
    }
}
