package com.reaream.app.data

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

class LocationProvider(private val context: Context) {

    private val _location = MutableStateFlow<Location?>(null)
    val location: StateFlow<Location?> = _location.asStateFlow()

    private val _address = MutableStateFlow<String?>(null)
    val address: StateFlow<String?> = _address.asStateFlow()

    private val _speedKmh = MutableStateFlow(0f)
    val speedKmh: StateFlow<Float> = _speedKmh.asStateFlow()

    private val _access = MutableStateFlow(LocationAccess.PRECISE)
    val access: StateFlow<LocationAccess> = _access.asStateFlow()

    private var locationManager: LocationManager? = null
    private var isRunning = false
    private var runningAccess: LocationAccess? = null
    private var lastLocation: Location? = null
    private var lastLocationTime: Long = 0L
    private val speedEstimator = SpeedEstimator()
    private val handler = Handler(Looper.getMainLooper())
    private val geocodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pendingGeocode = java.util.concurrent.atomic.AtomicReference<Location?>(null)
    private val speedResetRunnable = Runnable {
        // No location update for a while → assume stationary
        speedEstimator.markStationary()
        _speedKmh.value = 0f
        scheduleSpeedReset()
    }

    private fun scheduleSpeedReset() {
        handler.removeCallbacks(speedResetRunnable)
        if (isRunning) {
            handler.postDelayed(speedResetRunnable, SPEED_RESET_INTERVAL_MS)
        }
    }

    // Before API 30 the provider callbacks have no default body: a lambda crashes when location is switched on or off.
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onLocation(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
    }

    private fun onLocation(location: Location) {
        _speedKmh.value = speedEstimator.update(location.toSpeedFix())
        scheduleSpeedReset()

        // Skip duplicate updates from multiple providers (GPS + FUSED fire close together)
        val now = System.currentTimeMillis()
        val prev = lastLocation
        if (now - lastLocationTime < 1000L && prev != null && prev.distanceTo(location) < 1f) {
            return
        }

        Log.d(TAG, "Location update: ${location.latitude}, ${location.longitude}")

        lastLocation = location
        lastLocationTime = now

        _location.value = location
        reverseGeocode(location)
    }

    private fun Location.toSpeedFix() = SpeedFix(
        provider = provider.orEmpty(),
        latitude = latitude,
        longitude = longitude,
        timeMs = elapsedRealtimeNanos / 1_000_000L,
        accuracyM = if (hasAccuracy()) accuracy else null,
        speedMps = if (hasSpeed()) speed else null,
    )

    fun startUpdates() {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val access = locationAccess(fine, coarse)
        Log.d(TAG, "startUpdates called, isRunning=$isRunning, access=$access")
        _access.value = access
        if (isRunning && access == runningAccess) return
        // The permission changed while running: the provider set depends on it.
        stopUpdates()
        if (access == LocationAccess.DENIED) return

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = manager

        val providers = locationProvidersFor(access, Build.VERSION.SDK_INT)
        var started = false
        for (provider in providers) {
            try {
                // Registered even while switched off: updates start once the user turns location on.
                manager.requestLocationUpdates(
                    provider, 3_000L, 2f, locationListener, Looper.getMainLooper(),
                )
                Log.i(TAG, "Location updates started ($provider, enabled=${manager.isProviderEnabled(provider)})")
                started = true

                manager.getLastKnownLocation(provider)?.let {
                    Log.d(TAG, "Last known ($provider): ${it.latitude}, ${it.longitude}")
                    _location.value = it
                    reverseGeocode(it)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start $provider", e)
            }
        }
        isRunning = started
        runningAccess = if (started) access else null
        if (started) scheduleSpeedReset()
        if (!started) Log.e(TAG, "No location providers available")
    }

    fun recheckPermission() = startUpdates()

    fun stopUpdates() {
        if (!isRunning) return
        handler.removeCallbacks(speedResetRunnable)
        locationManager?.removeUpdates(locationListener)
        isRunning = false
        runningAccess = null
    }

    private fun reverseGeocode(location: Location) {
        try {
            if (!Geocoder.isPresent()) return
            val geocoder = Geocoder(context, Locale.getDefault())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                geocoder.getFromLocation(location.latitude, location.longitude, 1) { addresses ->
                    _address.value = addresses.firstOrNull()?.let { addr ->
                        listOfNotNull(addr.locality, addr.adminArea).joinToString(", ")
                    }
                }
            } else {
                // The pre-33 call blocks on a network lookup, and this runs on the main thread.
                // Only the newest location waits, so a slow lookup never leaves an older address behind.
                if (pendingGeocode.getAndSet(location) != null) return
                geocodeExecutor.execute {
                    val latest = pendingGeocode.getAndSet(null) ?: return@execute
                    try {
                        @Suppress("DEPRECATION")
                        val addresses = geocoder.getFromLocation(latest.latitude, latest.longitude, 1)
                        _address.value = addresses?.firstOrNull()?.let { addr ->
                            listOfNotNull(addr.locality, addr.adminArea).joinToString(", ")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Reverse geocoding failed", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Reverse geocoding failed", e)
        }
    }

    fun release() {
        stopUpdates()
        geocodeExecutor.shutdown()
    }

    companion object {
        private const val TAG = "LocationProvider"
        private const val SPEED_RESET_INTERVAL_MS = 5_000L
    }
}
