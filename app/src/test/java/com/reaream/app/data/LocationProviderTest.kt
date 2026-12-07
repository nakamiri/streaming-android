package com.reaream.app.data

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class LocationProviderTest {

    private var provider: LocationProvider? = null

    @After
    fun tearDown() {
        provider?.release()
    }

    @Test
    fun `location turned on after start still delivers updates`() {
        val app: Application = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val manager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val shadowManager = shadowOf(manager)
        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, false)
        shadowManager.setProviderEnabled(LocationManager.FUSED_PROVIDER, false)

        val provider = LocationProvider(app).also { provider = it }
        provider.startUpdates()
        assertNull(provider.location.value)

        shadowManager.setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        val fix = Location(LocationManager.GPS_PROVIDER).apply {
            latitude = 35.6814
            longitude = 139.767
            time = System.currentTimeMillis()
        }
        shadowManager.simulateLocation(fix)
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(35.6814, provider.location.value!!.latitude, 1e-9)
    }
}
