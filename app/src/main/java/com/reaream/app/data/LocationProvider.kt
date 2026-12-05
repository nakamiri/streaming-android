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

    private val _permissionDenied = MutableStateFlow(false)
    val permissionDenied: StateFlow<Boolean> = _permissionDenied.asStateFlow()

    private var locationManager: LocationManager? = null
    private var isRunning = false
    private var lastLocation: Location? = null
    private var lastLocationTime: Long = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val geocodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val pendingGeocode = java.util.concurrent.atomic.AtomicReference<Location?>(null)
    private val speedResetRunnable = Runnable {
        // No location update for a while → assume stationary
        if (_speedKmh.value > 0f) {
            _speedKmh.value = 0f
        }
        scheduleSpeedReset()
    }

    private fun scheduleSpeedReset() {
        handler.removeCallbacks(speedResetRunnable)
        if (isRunning) {
            handler.postDelayed(speedResetRunnable, SPEED_RESET_INTERVAL_MS)
        }
    }

    private val locationListener = LocationListener { location ->
        // Skip duplicate updates from multiple providers (GPS + FUSED fire close together)
        val now = System.currentTimeMillis()
        if (now - lastLocationTime < 1000L && lastLocation != null) {
            val dist = lastLocation!!.distanceTo(location)
            if (dist < 1f) return@LocationListener
        }

        Log.d(TAG, "Location update: ${location.latitude}, ${location.longitude}")

        // Calculate speed — prefer GPS sensor speed, fall back to distance-based
        val prev = lastLocation
        val prevTime = lastLocationTime
        if (location.hasSpeed() && location.speed > 0.5f) {
            _speedKmh.value = location.speed * 3.6f // m/s → km/h
        } else if (prev != null && now > prevTime) {
            val distMeters = prev.distanceTo(location)
            val timeSec = (now - prevTime) / 1000f
            if (timeSec > 0.5f && distMeters > 1f) {
                _speedKmh.value = (distMeters / timeSec) * 3.6f
            } else if (timeSec > 0.5f) {
                _speedKmh.value = 0f
            }
        }
        lastLocation = location
        lastLocationTime = now

        // Reset speed reset timer
        scheduleSpeedReset()

        _location.value = location
        reverseGeocode(location)
    }

    fun startUpdates() {
        Log.d(TAG, "startUpdates called, isRunning=$isRunning")
        if (isRunning) return
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        Log.d(TAG, "Location permission granted: $hasPerm")
        if (!hasPerm) {
            _permissionDenied.value = true
            return
        }
        _permissionDenied.value = false

        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = manager

        // Listen on both GPS and fused provider when available for best coverage
        val providers = buildList {
            add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
        }
        var started = false
        for (provider in providers) {
            try {
                if (!manager.isProviderEnabled(provider)) continue
                manager.requestLocationUpdates(
                    provider, 3_000L, 2f, locationListener, Looper.getMainLooper(),
                )
                Log.i(TAG, "Location updates started ($provider)")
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
        if (started) scheduleSpeedReset()
        if (!started) Log.e(TAG, "No location providers available")
    }

    fun recheckPermission() {
        if (_permissionDenied.value) {
            val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (hasPerm) {
                _permissionDenied.value = false
                startUpdates()
            }
        }
    }

    fun stopUpdates() {
        if (!isRunning) return
        handler.removeCallbacks(speedResetRunnable)
        locationManager?.removeUpdates(locationListener)
        isRunning = false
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
