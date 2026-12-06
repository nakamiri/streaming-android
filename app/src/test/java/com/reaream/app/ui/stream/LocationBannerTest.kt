package com.reaream.app.ui.stream

import com.reaream.app.data.LocationAccess
import com.reaream.app.data.model.ClockWidgetConfig
import com.reaream.app.data.model.LocationWidgetConfig
import com.reaream.app.data.model.MapWidgetConfig
import com.reaream.app.data.model.SpeedWidgetConfig
import com.reaream.app.data.model.WidgetSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocationBannerTest {

    private val clockOnly = WidgetSettings(clockWidget = ClockWidgetConfig(enabled = true))
    private val locationAndMap = WidgetSettings(
        locationWidget = LocationWidgetConfig(enabled = true),
        mapWidget = MapWidgetConfig(enabled = true),
    )
    private val speed = WidgetSettings(speedWidget = SpeedWidgetConfig(enabled = true))

    @Test
    fun `no banner when no widget uses the location`() {
        LocationAccess.entries.forEach { access ->
            assertNull(locationBanner(access, clockOnly))
        }
    }

    @Test
    fun `no banner with precise access`() {
        assertNull(locationBanner(LocationAccess.PRECISE, locationAndMap))
        assertNull(locationBanner(LocationAccess.PRECISE, speed))
    }

    @Test
    fun `denied access asks for the permission`() {
        assertEquals(LocationBanner.PERMISSION_NEEDED, locationBanner(LocationAccess.DENIED, locationAndMap))
        assertEquals(LocationBanner.PERMISSION_NEEDED, locationBanner(LocationAccess.DENIED, speed))
    }

    @Test
    fun `approximate access is enough for the location and map widgets`() {
        assertNull(locationBanner(LocationAccess.APPROXIMATE, locationAndMap))
    }

    @Test
    fun `approximate access cannot measure speed`() {
        assertEquals(LocationBanner.SPEED_NEEDS_PRECISE, locationBanner(LocationAccess.APPROXIMATE, speed))
    }
}
