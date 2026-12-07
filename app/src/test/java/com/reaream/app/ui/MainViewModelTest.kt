package com.reaream.app.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import androidx.lifecycle.viewModelScope
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.reaream.app.data.SettingsRepository
import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.AudioInputMode
import com.reaream.app.data.model.AudioSettings
import com.reaream.app.data.model.StreamConfig
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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

    private val app: Application = RuntimeEnvironment.getApplication()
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

        // The settings store is one per JVM: start every test from the defaults.
        runBlocking { SettingsRepository(app).update { AppSettings() } }
        viewModel = MainViewModel(app)
        await { viewModel.settings.value == AppSettings() }
    }

    @After
    fun tearDown() {
        unmockkAll()
        if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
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
    fun `a foreground service refused in the background stops the start with an error`() {
        val backgroundApp = spyk(app)
        every { backgroundApp.startForegroundService(any()) } throws IllegalStateException("not allowed")
        viewModel.viewModelScope.cancel()
        runBlocking {
            SettingsRepository(app).update {
                AppSettings(
                    streams = listOf(StreamConfig(url = "rtmp://example.invalid/live", streamKey = "dummy")),
                    audio = AudioSettings(inputMode = AudioInputMode.TEST_TONE),
                )
            }
        }
        viewModel = MainViewModel(backgroundApp)
        await { viewModel.settings.value.audio.inputMode == AudioInputMode.TEST_TONE }

        viewModel.toggleStreaming()
        pause()

        val state = viewModel.streamState.value
        assertFalse(state.isConnecting || state.isStreaming)
        assertNotNull(state.error)
    }

    private class Collector(val received: MutableList<Uri>, val stop: () -> Unit)

    private fun collectOAuthCallbacks(): Collector {
        val received = mutableListOf<Uri>()
        val job = viewModel.viewModelScope.launch { viewModel.oauthCallback.collect { received += it } }
        return Collector(received) { job.cancel(); pause() }
    }

    /** Runs the main looper until [done]. */
    private fun await(done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!done()) {
            assertTrue("timed out", System.currentTimeMillis() < deadline)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }

    /** Long enough for something that should not happen to show up. */
    private fun pause() {
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
