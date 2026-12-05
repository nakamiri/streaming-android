package com.reaream.app.data.model

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WidgetSettingsTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `default widget settings has all disabled`() {
        val settings = WidgetSettings()
        assertFalse(settings.clockWidget.enabled)
        assertFalse(settings.locationWidget.enabled)
    }

    @Test
    fun `clock widget default position is right-aligned top`() {
        val config = ClockWidgetConfig()
        assertEquals(1.0f, config.x, 0.01f)
        assertTrue(config.y < 0.1f)
        assertEquals(14, config.fontSize)
    }

    @Test
    fun `location widget default position is right-aligned`() {
        val config = LocationWidgetConfig()
        assertEquals(1.0f, config.x, 0.01f)
        assertEquals(12, config.fontSize)
    }

    @Test
    fun `clock format patterns are valid`() {
        assertEquals("HH:mm", ClockFormat.HH_MM.pattern)
        assertEquals("HH:mm:ss", ClockFormat.HH_MM_SS.pattern)
        assertEquals("hh:mm a", ClockFormat.TWELVE_HOUR.pattern)
    }

    @Test
    fun `widget settings serialization round trip`() {
        val settings = WidgetSettings(
            clockWidget = ClockWidgetConfig(
                enabled = true,
                format = ClockFormat.TWELVE_HOUR,
                x = 0.1f,
                y = 0.2f,
                fontSize = 20,
            ),
            locationWidget = LocationWidgetConfig(
                enabled = true,
                x = 0.3f,
                y = 0.4f,
                fontSize = 16,
            ),
        )

        val serialized = json.encodeToString(WidgetSettings.serializer(), settings)
        val deserialized = json.decodeFromString(WidgetSettings.serializer(), serialized)

        assertEquals(settings, deserialized)
    }

    @Test
    fun `deserialization with missing fields uses defaults`() {
        val minimal = """{"clockWidget":{"enabled":true}}"""
        val settings = json.decodeFromString(WidgetSettings.serializer(), minimal)

        assertTrue(settings.clockWidget.enabled)
        assertEquals(ClockFormat.HH_MM_SS, settings.clockWidget.format)
        assertFalse(settings.locationWidget.enabled)
    }

    @Test
    fun `x y coordinates are clamped in valid range by data class`() {
        val config = ClockWidgetConfig(x = 0.95f, y = 0.05f)
        assertTrue(config.x in 0f..1f)
        assertTrue(config.y in 0f..1f)
    }

    @Test
    fun `AppSettings includes widgets with defaults`() {
        val appSettings = AppSettings()
        assertNotNull(appSettings.widgets)
        assertFalse(appSettings.widgets.clockWidget.enabled)
    }

    @Test
    fun `speed widget default position is right-aligned`() {
        val config = SpeedWidgetConfig()
        assertFalse(config.enabled)
        assertEquals(1.0f, config.x, 0.01f)
        assertTrue(config.y < 0.1f)
        assertEquals(14, config.fontSize)
        assertEquals(SpeedUnit.KMH, config.unit)
    }

    @Test
    fun `speed unit enum values`() {
        assertEquals("km/h", SpeedUnit.KMH.label)
        assertEquals("mph", SpeedUnit.MPH.label)
        assertEquals(2, SpeedUnit.entries.size)
    }

    @Test
    fun `speed widget serialization round trip`() {
        val config = SpeedWidgetConfig(
            enabled = true,
            x = 0.5f,
            y = 0.5f,
            fontSize = 20,
            unit = SpeedUnit.MPH,
        )
        val settings = WidgetSettings(speedWidget = config)
        val serialized = json.encodeToString(WidgetSettings.serializer(), settings)
        val deserialized = json.decodeFromString(WidgetSettings.serializer(), serialized)
        assertEquals(settings, deserialized)
        assertEquals(SpeedUnit.MPH, deserialized.speedWidget.unit)
    }

    @Test
    fun `widget settings without speedWidget deserializes with defaults`() {
        val old = """{"clockWidget":{"enabled":false},"locationWidget":{"enabled":false}}"""
        val settings = json.decodeFromString(WidgetSettings.serializer(), old)
        assertFalse(settings.speedWidget.enabled)
        assertEquals(SpeedUnit.KMH, settings.speedWidget.unit)
    }

    @Test
    fun `map widget default values`() {
        val config = MapWidgetConfig()
        assertFalse(config.enabled)
        assertEquals(0.01f, config.x, 0.01f)
        assertEquals(0.01f, config.y, 0.01f)
        assertEquals(120, config.sizeDp)
        assertEquals(15, config.zoom)
        assertTrue(config.showMarker)
    }

    @Test
    fun `map widget serialization round trip`() {
        val config = MapWidgetConfig(
            enabled = true,
            x = 0.5f,
            y = 0.5f,
            sizeDp = 160,
            zoom = 12,
            showMarker = false,
        )
        val settings = WidgetSettings(mapWidget = config)
        val serialized = json.encodeToString(WidgetSettings.serializer(), settings)
        val deserialized = json.decodeFromString(WidgetSettings.serializer(), serialized)
        assertEquals(settings, deserialized)
        assertEquals(160, deserialized.mapWidget.sizeDp)
        assertEquals(12, deserialized.mapWidget.zoom)
        assertFalse(deserialized.mapWidget.showMarker)
    }

    @Test
    fun `widget settings without mapWidget deserializes with defaults`() {
        val old = """{"clockWidget":{"enabled":false}}"""
        val settings = json.decodeFromString(WidgetSettings.serializer(), old)
        assertFalse(settings.mapWidget.enabled)
        assertEquals(120, settings.mapWidget.sizeDp)
        assertEquals(15, settings.mapWidget.zoom)
    }

    @Test
    fun `landscape positions are kept apart from portrait positions`() {
        val moved = ClockWidgetConfig().withPosition(landscape = true, x = 0.3f, y = 0.4f)
        assertEquals(0.3f, moved.xFor(landscape = true), 0.001f)
        assertEquals(0.4f, moved.yFor(landscape = true), 0.001f)
        assertEquals(ClockWidgetConfig().x, moved.xFor(landscape = false), 0.001f)
        assertEquals(ClockWidgetConfig().y, moved.yFor(landscape = false), 0.001f)
    }

    @Test
    fun `default landscape text widgets leave room for each other`() {
        // A 14sp badge is about 86 px tall at density 2.625; the smallest landscape frame is 720 px high.
        val minGap = 86f / 720f
        val ys = listOf(
            ClockWidgetConfig().landscapeY,
            SpeedWidgetConfig().landscapeY,
            LocationWidgetConfig().landscapeY,
        ).sorted()
        assertTrue(ys.zipWithNext().all { (a, b) -> b - a >= minGap })
    }

    @Test
    fun `settings stored before landscape positions existed load with landscape defaults`() {
        val stored = """{"clockWidget":{"enabled":true,"x":0.2,"y":0.3,"fontSize":20}}"""
        val clock = json.decodeFromString<WidgetSettings>(stored).clockWidget
        assertEquals(0.2f, clock.x, 0.001f)
        assertEquals(ClockWidgetConfig().landscapeY, clock.landscapeY, 0.001f)
    }

    @Test
    fun `reset restores only the given orientation and the sizes`() {
        val edited = WidgetSettings(
            clockWidget = ClockWidgetConfig(x = 0.5f, y = 0.5f, fontSize = 30, landscapeX = 0.6f, landscapeY = 0.6f),
            mapWidget = MapWidgetConfig(sizeDp = 300, landscapeX = 0.7f, landscapeY = 0.7f),
        )
        val reset = edited.withDefaultLayout(landscape = true)
        assertEquals(ClockWidgetConfig().landscapeX, reset.clockWidget.landscapeX, 0.001f)
        assertEquals(ClockWidgetConfig().landscapeY, reset.clockWidget.landscapeY, 0.001f)
        assertEquals(0.5f, reset.clockWidget.x, 0.001f)
        assertEquals(ClockWidgetConfig().fontSize, reset.clockWidget.fontSize)
        assertEquals(MapWidgetConfig().landscapeX, reset.mapWidget.landscapeX, 0.001f)
        assertEquals(MapWidgetConfig().sizeDp, reset.mapWidget.sizeDp)
    }

    @Test
    fun `frame orientation follows width and height`() {
        assertTrue(isLandscapeFrame(1920, 1080))
        assertFalse(isLandscapeFrame(1080, 1920))
    }
}
