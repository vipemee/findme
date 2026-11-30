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

    private fun feature(lon: Double, lat: Double, acc: Double?): String {
        val accJson = if (acc == null) "null" else acc.toString()
        return """{"type":"Feature","geometry":{"type":"Point","coordinates":[$lon,$lat]},"properties":{"timestamp":"2026-11-29T12:00:00.000Z","accuracy_m":$accJson,"provider":"gps"}}"""
    }

    @Test
    fun `geojson variant - worse fix with previous inside its circle keeps previous`() {
        // User scenario: previous 15 m accuracy, new fix 45 m, previous point inside the 45 m circle.
        val prev = feature(prevLon, prevLat, 15.0)
        val fresh = feature(nearLon, prevLat, 45.0)
        assertTrue(PositionPolicy.keepPrevious(prev, fresh))
    }

    @Test
    fun `geojson variant - better fix replaces previous`() {
        val prev = feature(prevLon, prevLat, 45.0)
        val fresh = feature(nearLon, prevLat, 15.0)
        assertFalse(PositionPolicy.keepPrevious(prev, fresh))
    }

}
