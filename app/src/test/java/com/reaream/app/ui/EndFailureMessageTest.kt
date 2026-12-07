package com.reaream.app.ui

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndFailureMessageTest {

    private val error = Exception("refused")

    @Test
    fun `a broadcast that has ended or is gone needs nothing more`() {
        assertNull(endFailureMessage(Result.success("complete"), error))
        assertNull(endFailureMessage(Result.success(null), error))
    }

    @Test
    fun `a live broadcast is to be ended from the list`() {
        assertTrue(endFailureMessage(Result.success("live"), error)!!.contains("終了してください"))
    }

    @Test
    fun `a broadcast that never went live is to be deleted from the list`() {
        assertTrue(endFailureMessage(Result.success("ready"), error)!!.contains("削除してください"))
    }

    @Test
    fun `an unknown status says to check the list`() {
        assertTrue(endFailureMessage(Result.failure(Exception("offline")), error)!!.contains("状態を確認"))
    }
}
