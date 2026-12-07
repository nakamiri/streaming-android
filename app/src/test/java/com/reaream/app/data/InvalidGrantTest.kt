package com.reaream.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InvalidGrantTest {

    @Test
    fun `revoked refresh token is invalid_grant`() {
        assertTrue(isInvalidGrant(400, """{"error": "invalid_grant", "error_description": "Token has been expired or revoked."}"""))
    }

    @Test
    fun `other token errors keep the sign-in`() {
        assertFalse(isInvalidGrant(400, """{"error": "invalid_request"}"""))
        assertFalse(isInvalidGrant(401, """{"error": "invalid_client"}"""))
        assertFalse(isInvalidGrant(500, """{"error": "invalid_grant"}"""))
        assertFalse(isInvalidGrant(400, "<html>Bad Request</html>"))
    }
}
