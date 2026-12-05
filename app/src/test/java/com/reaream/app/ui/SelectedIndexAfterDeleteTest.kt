package com.reaream.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class SelectedIndexAfterDeleteTest {

    @Test
    fun `deleting a stream before the selected one keeps the same stream selected`() {
        assertEquals(1, selectedIndexAfterDelete(selectedIndex = 2, deletedIndex = 0, remainingCount = 2))
    }

    @Test
    fun `deleting a stream after the selected one leaves the index alone`() {
        assertEquals(0, selectedIndexAfterDelete(selectedIndex = 0, deletedIndex = 2, remainingCount = 2))
    }

    @Test
    fun `deleting the selected stream selects the one that takes its place`() {
        assertEquals(1, selectedIndexAfterDelete(selectedIndex = 1, deletedIndex = 1, remainingCount = 2))
    }

    @Test
    fun `deleting the selected last stream selects the new last one`() {
        assertEquals(1, selectedIndexAfterDelete(selectedIndex = 2, deletedIndex = 2, remainingCount = 2))
    }
}
