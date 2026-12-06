package com.reaream.app.streaming

import org.junit.Assert.assertEquals
import org.junit.Test

class ThermalPolicyTest {
    private val policy = ThermalPolicy(holdNs = 60)

    @Test
    fun `moderate heat changes nothing`() {
        assertEquals(ThermalLevel.NORMAL, policy.update(status = 2, nowNs = 0))
    }

    @Test
    fun `severe heat reduces at once`() {
        assertEquals(ThermalLevel.REDUCED, policy.update(status = 3, nowNs = 0))
    }

    @Test
    fun `critical heat and above lower the frame rate at once`() {
        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 4, nowNs = 0))
        policy.reset()
        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 6, nowNs = 0))
    }

    @Test
    fun `the level stays while the status is only a little lower`() {
        policy.update(status = 4, nowNs = 0)

        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 3, nowNs = 1_000))
        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 2, nowNs = 2_000))
    }

    @Test
    fun `the level is released after the device stayed cool for the hold time`() {
        policy.update(status = 4, nowNs = 0)

        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 1, nowNs = 100))
        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 0, nowNs = 159))
        assertEquals(ThermalLevel.NORMAL, policy.update(status = 0, nowNs = 160))
    }

    @Test
    fun `heating up again restarts the hold time`() {
        policy.update(status = 3, nowNs = 0)
        policy.update(status = 1, nowNs = 100)
        policy.update(status = 2, nowNs = 130)

        assertEquals(ThermalLevel.REDUCED, policy.update(status = 1, nowNs = 170))
        assertEquals(ThermalLevel.REDUCED, policy.update(status = 1, nowNs = 229))
        assertEquals(ThermalLevel.NORMAL, policy.update(status = 1, nowNs = 230))
    }

    @Test
    fun `a reduced stream still drops to the low frame rate when it gets hotter`() {
        policy.update(status = 3, nowNs = 0)

        assertEquals(ThermalLevel.LOW_FPS, policy.update(status = 4, nowNs = 10))
    }

    @Test
    fun `reset returns to normal`() {
        policy.update(status = 5, nowNs = 0)
        policy.reset()

        assertEquals(ThermalLevel.NORMAL, policy.level)
    }
}
