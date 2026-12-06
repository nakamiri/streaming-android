package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedEstimatorTest {

    private val baseLat = 35.6814
    private val baseLng = 139.7670

    private fun fix(
        provider: String,
        timeMs: Long,
        northM: Double = 0.0,
        accuracyM: Float? = 5f,
        speedMps: Float? = null,
    ) = SpeedFix(
        provider = provider,
        latitude = baseLat + northM / METERS_PER_DEGREE_LAT,
        longitude = baseLng,
        timeMs = timeMs,
        accuracyM = accuracyM,
        speedMps = speedMps,
    )

    @Test
    fun `distanceMeters matches a known north offset`() {
        val d = distanceMeters(baseLat, baseLng, baseLat + 100.0 / METERS_PER_DEGREE_LAT, baseLng)
        assertEquals(100.0, d, 0.01)
    }

    @Test
    fun `stationary phone reads zero when GPS and FUSED disagree on position`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0, accuracyM = 12f, speedMps = 0f))
        // 7.5 m in 3 s would be 9 km/h if the two providers' positions were compared.
        val afterFused = estimator.update(fix("fused", 3_000, northM = 7.5, accuracyM = 15f))
        val afterGps = estimator.update(fix("gps", 6_000, northM = 1.0, accuracyM = 12f, speedMps = 0.2f))

        assertEquals(0f, afterFused, 0f)
        assertEquals(0f, afterGps, 0f)
    }

    @Test
    fun `jitter inside the accuracy of one provider reads zero`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0, accuracyM = 10f))
        val a = estimator.update(fix("gps", 3_000, northM = 6.0, accuracyM = 10f))
        val b = estimator.update(fix("gps", 6_000, northM = -4.0, accuracyM = 10f))

        assertEquals(0f, a, 0f)
        assertEquals(0f, b, 0f)
    }

    @Test
    fun `alternating providers with offset positions read zero`() {
        val estimator = SpeedEstimator()
        val readings = listOf(
            estimator.update(fix("gps", 0, northM = 0.0)),
            estimator.update(fix("fused", 1_500, northM = 20.0)),
            estimator.update(fix("gps", 3_000, northM = 0.5)),
            estimator.update(fix("fused", 4_500, northM = 20.5)),
        )

        assertEquals(listOf(0f, 0f, 0f, 0f), readings)
    }

    @Test
    fun `speed reported by the fix is used`() {
        val estimator = SpeedEstimator()
        val kmh = estimator.update(fix("gps", 0, speedMps = 10f))

        assertEquals(36f, kmh, 0.01f)
    }

    @Test
    fun `fix without speed does not replace a recent reported speed`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("fused", 0, northM = 0.0, accuracyM = 20f))
        estimator.update(fix("gps", 1_000, northM = 10.0, speedMps = 10f))
        val kmh = estimator.update(fix("fused", 2_000, northM = 15.0, accuracyM = 20f))

        assertEquals(36f, kmh, 0.01f)
    }

    @Test
    fun `movement beyond accuracy without reported speed gives distance over time`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0))
        val kmh = estimator.update(fix("gps", 4_000, northM = 100.0))

        assertEquals(90f, kmh, 0.1f)
    }

    @Test
    fun `reported speed of zero wins over a position jump`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0, speedMps = 0f))
        val kmh = estimator.update(fix("gps", 3_000, northM = 40.0, speedMps = 0f))

        assertEquals(0f, kmh, 0f)
    }

    @Test
    fun `slow movement adds up across fixes until it exceeds accuracy`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0, accuracyM = 3f))
        val first = estimator.update(fix("gps", 3_000, northM = 4.0, accuracyM = 3f))
        val second = estimator.update(fix("gps", 6_000, northM = 8.0, accuracyM = 3f))

        assertEquals(0f, first, 0f)
        assertEquals(4.8f, second, 0.05f)
    }

    @Test
    fun `slow drift over a long time does not turn into speed`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, northM = 0.0, accuracyM = 3f))
        var northM = 0.0
        val readings = (1..20).map { i ->
            northM += 0.9
            estimator.update(fix("gps", i * 3_000L, northM = northM, accuracyM = 3f))
        }

        assertEquals(List(20) { 0f }, readings)
    }

    @Test
    fun `markStationary resets the speed`() {
        val estimator = SpeedEstimator()
        estimator.update(fix("gps", 0, speedMps = 10f))
        estimator.markStationary()
        val kmh = estimator.update(fix("fused", 1_000, accuracyM = 20f))

        assertEquals(0f, kmh, 0f)
    }

    private companion object {
        const val METERS_PER_DEGREE_LAT = 111_194.93
    }
}
