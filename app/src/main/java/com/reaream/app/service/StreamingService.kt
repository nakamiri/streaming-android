package com.reaream.app.service

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.reaream.app.MainActivity
import com.reaream.app.R
import com.reaream.app.ReareamApplication
import com.reaream.app.data.SettingsRepository
import com.reaream.app.data.model.AppSettings
import com.reaream.app.data.model.AudioInputMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

class StreamingService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Replaced in tests.
    internal var settingsSource: () -> Flow<AppSettings> = { SettingsRepository(applicationContext).settings }
    private val settings by lazy { settingsSource() }
    private val notificationManager by lazy { getSystemService(NotificationManager::class.java) }
    private var inForeground = false
    private var settingsJob: Job? = null
    private var latestSettings: AppSettings? = null
    private var statusText: String = ""

    // With the screen off the CPU may sleep; a stream fed over RTMP has no camera to keep the device awake.
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startForegroundWithNotification()
            ACTION_UPDATE_INFO -> {
                if (inForeground) {
                    statusText = intent.getStringExtra(EXTRA_STATUS_TEXT).orEmpty()
                    postNotification()
                } else {
                    // startId keeps a start request queued behind this one alive.
                    stopSelf(startId)
                }
            }
            ACTION_STOP -> {
                inForeground = false
                statusText = ""
                settingsJob?.cancel()
                settingsJob = null
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            else -> if (!inForeground) stopSelf(startId)
        }
        // A restart could not bring the stream back, so it would only leave an idle service.
        return START_NOT_STICKY
    }

    private fun startForegroundWithNotification() {
        // Built from what is already in memory: reading settings here would block the main thread.
        val notification = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(NOTIFICATION_ID, notification, foregroundServiceTypes())
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        inForeground = true
        acquireWakeLock()

        if (settingsJob == null) {
            settingsJob = serviceScope.launch {
                settings.collect {
                    latestSettings = it
                    postNotification()
                }
            }
        }
    }

    private fun foregroundServiceTypes(): Int {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        // Keeps the location widgets updating in the background; the type may only be used with the permission.
        val hasLocation = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (hasLocation) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return types
    }

    private fun postNotification() {
        // A notification posted outside the foreground state would outlive the service.
        if (!inForeground) return
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "reaream:streaming")
            .apply {
                setReferenceCounted(false)
                // A stream has no fixed length; the lock is released when the stream stops or the service dies.
                @Suppress("WakelockTimeout")
                acquire()
            }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createContentIntent(): PendingIntent {
        return PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildNotification(): android.app.Notification {
        val text = statusText.ifBlank { latestSettings?.let(::sourceText) }

        return NotificationCompat.Builder(this, ReareamApplication.STREAMING_CHANNEL_ID)
            .setContentTitle(getString(R.string.stream_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(createContentIntent())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun sourceText(settings: AppSettings): String {
        val sourceLabel = when (settings.audio.inputMode) {
            AudioInputMode.MICROPHONE -> getString(R.string.stream_notification_source_mic)
            AudioInputMode.TEST_TONE -> getString(R.string.stream_notification_source_tone)
            AudioInputMode.RTMP_RECEIVE -> getString(R.string.stream_notification_source_rtmp)
        }
        return getString(R.string.stream_notification_text, sourceLabel)
    }

    companion object {
        const val ACTION_START = "com.reaream.app.action.START_STREAMING"
        const val ACTION_STOP = "com.reaream.app.action.STOP_STREAMING"
        const val ACTION_UPDATE_INFO = "com.reaream.app.action.UPDATE_STREAM_INFO"
        const val EXTRA_STATUS_TEXT = "status_text"

        private const val NOTIFICATION_ID = 1001
    }
}
