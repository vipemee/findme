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
        assertTrue(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `better or equal fix replaces previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 100.0, prevLon, prevLat, 0L, newAccM = 10.0, nearLon, prevLat, 0L))
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 100.0, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `worse fix but previous outside its circle replaces previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 50.0, farLon, prevLat, 0L))
    }

    @Test
    fun `missing accuracy never keeps previous`() {
        assertFalse(PositionPolicy.keepPrevious(prevAccM = null, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = null, nearLon, prevLat, 0L))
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

    @Test
    fun `network-grade fix (accuracy over 100 m) is rejected`() {
        assertTrue(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 8000.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `teleport spike (impossible speed, beyond accuracy circles) is rejected`() {
        // ~73 m in 1 s = 73 m/s > 40 m/s, and 73 m > 10 + 50 m of accuracy radii
        assertTrue(PositionPolicy.keepPrevious(prevAccM = 10.0, prevLon, prevLat, 1_000L, newAccM = 50.0, farLon, prevLat, 2_000L))
    }

    @Test
    fun `plausible fast move (within accuracy circles) is accepted`() {
        // 73 m in 10 s = 7.3 m/s, but distance covered by accuracy radii is not required at low speed
        assertFalse(PositionPolicy.keepPrevious(prevAccM = 60.0, prevLon, prevLat, 1_000L, newAccM = 60.0, farLon, prevLat, 11_000L))
    }

}
