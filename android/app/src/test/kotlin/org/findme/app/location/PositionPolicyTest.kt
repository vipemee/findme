package org.findme.app.location

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests for the "current position" display policy (keep previous if more accurate and inside the new circle). */
class PositionPolicyTest {

    // ~7 m apart at this latitude (0.0001 deg lon)
    private val prevLon = 2.3522; private val prevLat = 48.8566
    private val nearLon = 2.3523
    private val farLon = 2.3532 // ~73 m apart

    @Test
    fun `worse fix with previous inside its circle keeps previous`() {
        assertTrue(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, newAccM = 100.0, nearLon, prevLat))
    }

    @Test
    fun `better or equal fix replaces previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 100.0, prevLon, prevLat, newAccM = 10.0, nearLon, prevLat))
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 100.0, prevLon, prevLat, newAccM = 100.0, nearLon, prevLat))
    }

    @Test
    fun `worse fix but previous outside its circle replaces previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, newAccM = 50.0, farLon, prevLat))
    }

    @Test
    fun `missing accuracy never keeps previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = null, prevLon, prevLat, newAccM = 100.0, nearLon, prevLat))
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, newAccM = null, nearLon, prevLat))
    }
}
