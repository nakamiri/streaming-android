package com.reaream.app.service

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Resources
import android.os.Looper
import com.reaream.app.data.model.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StreamingServiceTest {

    private lateinit var controller: ServiceController<StreamingService>
    private lateinit var service: StreamingService
    private val settings = MutableStateFlow(AppSettings())
    private var nextStartId = 1

    @Before
    fun setUp() {
        controller = Robolectric.buildService(StreamingService::class.java).create()
        service = controller.get()
        service.settingsSource = { settings }
        // Unit tests run without the app's resources, so the service's string lookups get stand-ins.
        val base = service.baseContext
        val resources = FakeStrings(base.resources)
        ReflectionHelpers.setField(ContextWrapper::class.java, service, "mBase", object : ContextWrapper(base) {
            override fun getResources(): Resources = resources
        })
    }

    @Suppress("DEPRECATION")
    private class FakeStrings(real: Resources) : Resources(real.assets, real.displayMetrics, real.configuration) {
        override fun getString(id: Int): String = "string"
        override fun getString(id: Int, vararg formatArgs: Any?): String = "string " + formatArgs.joinToString()
    }

    private fun send(action: String?, statusText: String? = null): Int {
        val intent = action?.let {
            Intent(service, StreamingService::class.java).setAction(it).apply {
                if (statusText != null) putExtra(StreamingService.EXTRA_STATUS_TEXT, statusText)
            }
        }
        val result = service.onStartCommand(intent, 0, nextStartId++)
        shadowOf(Looper.getMainLooper()).idle()
        return result
    }

    private fun postedNotification(): Notification? {
        val manager = service.getSystemService(NotificationManager::class.java)
        return shadowOf(manager).getNotification(NOTIFICATION_ID)
    }

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    @Test
    fun `start puts the service in the foreground with a notification`() {
        send(StreamingService.ACTION_START)

        assertNotNull(shadowOf(service).lastForegroundNotification)
        assertNotNull(postedNotification())
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `update after start shows the status text`() {
        send(StreamingService.ACTION_START)

        send(StreamingService.ACTION_UPDATE_INFO, statusText = "LIVE 00:10")

        assertEquals("LIVE 00:10", postedNotification()?.text())
        assertFalse(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `update without start posts nothing and stops the service`() {
        send(StreamingService.ACTION_UPDATE_INFO, statusText = "LIVE 00:10")

        assertNull(postedNotification())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `update after stop posts nothing`() {
        send(StreamingService.ACTION_START)
        send(StreamingService.ACTION_STOP)

        send(StreamingService.ACTION_UPDATE_INFO, statusText = "LIVE 00:10")

        assertNull(postedNotification())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `settings change after stop posts nothing`() {
        send(StreamingService.ACTION_START)
        send(StreamingService.ACTION_STOP)

        settings.value = AppSettings(selectedStreamIndex = 1)
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(postedNotification())
    }

    @Test
    fun `start after stop goes back to the foreground and follows settings again`() {
        send(StreamingService.ACTION_START)
        send(StreamingService.ACTION_STOP)

        send(StreamingService.ACTION_START)
        send(StreamingService.ACTION_UPDATE_INFO, statusText = "LIVE 00:01")

        assertEquals("LIVE 00:01", postedNotification()?.text())
    }

    @Test
    fun `the CPU is kept awake while the service is in the foreground`() {
        send(StreamingService.ACTION_START)

        assertTrue(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun `the wake lock is released when the stream stops`() {
        send(StreamingService.ACTION_START)
        send(StreamingService.ACTION_STOP)

        assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun `the wake lock is released when the service is destroyed while live`() {
        send(StreamingService.ACTION_START)
        controller.destroy()

        assertFalse(org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld)
    }

    @Test
    fun `service asks not to be restarted after its process is killed`() {
        assertEquals(Service.START_NOT_STICKY, send(StreamingService.ACTION_START))
        assertEquals(Service.START_NOT_STICKY, send(StreamingService.ACTION_UPDATE_INFO))
        assertEquals(Service.START_NOT_STICKY, send(StreamingService.ACTION_STOP))
    }

    @Test
    fun `restart without an intent posts nothing and stops the service`() {
        send(action = null)

        assertNull(postedNotification())
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `start goes to the foreground without waiting for settings`() {
        val release = CountDownLatch(1)
        val read = CountDownLatch(1)
        val waitedOut = AtomicBoolean(false)
        service.settingsSource = {
            flow {
                waitedOut.set(!release.await(10, TimeUnit.SECONDS))
                read.countDown()
                emit(AppSettings())
            }.flowOn(Dispatchers.IO)
        }

        service.onStartCommand(Intent(service, StreamingService::class.java).setAction(StreamingService.ACTION_START), 0, 1)
        val inForeground = shadowOf(service).lastForegroundNotification != null
        release.countDown()

        assertTrue(read.await(20, TimeUnit.SECONDS))
        assertTrue(inForeground)
        assertFalse(waitedOut.get())
    }

    @Test
    fun `notification names the audio source once settings are read`() {
        val lateSettings = MutableSharedFlow<AppSettings>()
        service.settingsSource = { lateSettings }
        send(StreamingService.ACTION_START)
        val before = postedNotification()?.text()

        runBlocking { lateSettings.emit(AppSettings()) }
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(before)
        assertEquals("string string", postedNotification()?.text())
    }

    private companion object {
        const val NOTIFICATION_ID = 1001
    }
}
