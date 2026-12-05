package com.reaream.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationAccessTest {

    @Test
    fun `fine permission gives precise access`() {
        assertEquals(LocationAccess.PRECISE, locationAccess(fineGranted = true, coarseGranted = true))
        assertEquals(LocationAccess.PRECISE, locationAccess(fineGranted = true, coarseGranted = false))
    }

    @Test
    fun `coarse permission alone gives approximate access`() {
        assertEquals(LocationAccess.APPROXIMATE, locationAccess(fineGranted = false, coarseGranted = true))
    }

    @Test
    fun `no permission gives no access`() {
        assertEquals(LocationAccess.DENIED, locationAccess(fineGranted = false, coarseGranted = false))
    }

    @Test
    fun `precise access listens to GPS, and to the fused provider where it exists`() {
        assertEquals(listOf("gps"), locationProvidersFor(LocationAccess.PRECISE, sdkInt = 30))
        assertEquals(listOf("gps", "fused"), locationProvidersFor(LocationAccess.PRECISE, sdkInt = 31))
    }

    @Test
    fun `approximate access never asks for GPS`() {
        assertEquals(listOf("network"), locationProvidersFor(LocationAccess.APPROXIMATE, sdkInt = 30))
        assertEquals(listOf("network", "fused"), locationProvidersFor(LocationAccess.APPROXIMATE, sdkInt = 31))
        assertFalse("gps" in locationProvidersFor(LocationAccess.APPROXIMATE, sdkInt = 35))
    }

    @Test
    fun `no access listens to nothing`() {
        assertTrue(locationProvidersFor(LocationAccess.DENIED, sdkInt = 35).isEmpty())
    }
}
