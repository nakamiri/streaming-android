package com.reaream.app.ui

import android.app.Application
import android.content.Context
import android.os.Looper
import android.os.PowerManager
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.robolectric.RuntimeEnvironment
import com.reaream.app.data.BroadcastNotUsableException
import com.reaream.app.data.YouTubeApiClient
import com.reaream.app.data.model.AuthType
import com.reaream.app.data.model.StreamConfig
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowPowerManager
import java.util.concurrent.Executor

/** The Go Live tap on an account-linked stream, up to the point where the stream would start. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [YouTubeStartGuardTest.NoThermalService::class])
class YouTubeStartGuardTest {

    /** Off-device there is no thermal service to register the view model's listener with. */
    @Implements(PowerManager::class)
    class NoThermalService : ShadowPowerManager() {
        @Implementation
        fun addThermalStatusListener(executor: Executor, listener: PowerManager.OnThermalStatusChangedListener) = Unit
    }

    @get:Rule val tempDir = TemporaryFolder()

    private val app: Application = RuntimeEnvironment.getApplication()
    private lateinit var settingsStore: TestSettingsStore
    private val setup = CompletableDeferred<Result<Pair<String, YouTubeApiClient.StreamIngestion>>>()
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

        mockkConstructor(YouTubeApiClient::class)
        coEvery { anyConstructed<YouTubeApiClient>().listBroadcasts("upcoming") } returns
            Result.success(listOf(YouTubeApiClient.BroadcastInfo("b1", "Prepared", "ready")))
        coEvery { anyConstructed<YouTubeApiClient>().listBroadcasts("active") } returns Result.success(emptyList())
        coEvery {
            anyConstructed<YouTubeApiClient>().setupAndGetIngestion(any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers { setup.await() }

        settingsStore = TestSettingsStore(tempDir.root)
        viewModel = MainViewModel(app, settingsStore.repository)
        viewModel.addStreamFromWizard(StreamConfig(name = "YT", authType = AuthType.YOUTUBE_OAUTH))
        await { viewModel.settings.value.let { it.streams.size == 2 && it.selectedStreamIndex == 1 } }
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
    fun `the selected stream cannot change between the Go Live tap and the start`() {
        viewModel.toggleStreaming()
        await { viewModel.broadcastPicker.value.broadcasts.isNotEmpty() }
        assertTrue(viewModel.startPending.value)
        assertFalse(selects(0))

        viewModel.startWithBroadcast("b1")
        await { !viewModel.broadcastPicker.value.isVisible }
        assertTrue(viewModel.startPending.value)
        assertFalse(selects(0))
    }

    @Test
    fun `a second Go Live tap during the setup does not list the broadcasts again`() {
        viewModel.toggleStreaming()
        await { viewModel.broadcastPicker.value.broadcasts.isNotEmpty() }
        viewModel.startWithBroadcast("b1")

        viewModel.toggleStreaming()
        pause()

        coVerify(exactly = 1) { anyConstructed<YouTubeApiClient>().listBroadcasts("upcoming") }
        assertFalse(viewModel.broadcastPicker.value.isVisible)
    }

    @Test
    fun `a broadcast without a bound stream comes back to the picker with the reason and without that broadcast`() {
        viewModel.toggleStreaming()
        await { viewModel.broadcastPicker.value.broadcasts.isNotEmpty() }
        viewModel.startWithBroadcast("b1")

        setup.complete(Result.failure(BroadcastNotUsableException("no bound stream")))
        await { viewModel.broadcastPicker.value.isVisible }

        val picker = viewModel.broadcastPicker.value
        assertNotNull(picker.notice)
        assertEquals(emptyList<YouTubeApiClient.BroadcastInfo>(), picker.broadcasts)
        assertTrue(viewModel.startPending.value)
        assertFalse(viewModel.streamState.value.isConnecting)
    }

    @Test
    fun `closing the picker gives the stream list back`() {
        viewModel.toggleStreaming()
        await { viewModel.broadcastPicker.value.broadcasts.isNotEmpty() }

        viewModel.dismissBroadcastPicker()

        assertFalse(viewModel.startPending.value)
        viewModel.selectStream(0)
        await { viewModel.settings.value.selectedStreamIndex == 0 }
    }

    /** Asks for stream [index] and reports whether it became the selected one. */
    private fun selects(index: Int): Boolean {
        viewModel.selectStream(index)
        pause()
        return viewModel.settings.value.selectedStreamIndex == index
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

    /** Long enough for a settings write that should not happen to show up. */
    private fun pause() {
        repeat(30) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
    }
}
