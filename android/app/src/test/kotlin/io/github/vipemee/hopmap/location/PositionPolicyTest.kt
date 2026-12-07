package io.github.vipemee.hopmap.location

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tests for the "current position" display policy (keep previous if more accurate and inside the new circle). */
class PositionPolicyTest {

    // ~7 m apart at this latitude (0.0001 deg lon)
    private val prevLon = 2.3522; private val prevLat = 48.8566
    private val nearLon = 2.3523
    private val farLon = 2.3532 // ~73 m apart

    // Thresholds are user settings at runtime; the tests pass them explicitly.
    private val maxAcc = 100.0
    private val maxSpeed = 40.0
    private val margin = 10.0

    private fun keepPrev(
        prevAccM: Double?, prevLon: Double, prevLat: Double, prevTimeMs: Long,
        newAccM: Double?, newLon: Double, newLat: Double, newTimeMs: Long,
        moving: Boolean = true,
    ) = PositionPolicy.keepPrevious(
        prevAccM, prevLon, prevLat, prevTimeMs,
        newAccM, newLon, newLat, newTimeMs,
        moving = moving,
        maxAccuracyM = maxAcc,
        maxSpeedMps = maxSpeed,
        stationaryMarginM = margin,
    )

    @Test
    fun `worse fix with previous inside its circle keeps previous`() {
        assertTrue(keepPrev(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `better or equal fix replaces previous`() {
        assertFalse(keepPrev(prevAccM = 100.0, prevLon, prevLat, 0L, newAccM = 10.0, nearLon, prevLat, 0L))
        assertFalse(keepPrev(prevAccM = 100.0, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `worse fix but previous outside its circle replaces previous`() {
        assertFalse(keepPrev(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 50.0, farLon, prevLat, 0L))
    }

    @Test
    fun `missing accuracy never keeps previous`() {
        assertFalse(keepPrev(prevAccM = null, prevLon, prevLat, 0L, newAccM = 100.0, nearLon, prevLat, 0L))
        assertFalse(keepPrev(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = null, nearLon, prevLat, 0L))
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
        assertTrue(
            PositionPolicy.keepPrevious(
                prev, fresh,
                maxAccuracyM = maxAcc, maxSpeedMps = maxSpeed, stationaryMarginM = margin,
            )
        )
    }

    @Test
    fun `geojson variant - better fix replaces previous`() {
        val prev = feature(prevLon, prevLat, 45.0)
        val fresh = feature(nearLon, prevLat, 15.0)
        assertFalse(
            PositionPolicy.keepPrevious(
                prev, fresh,
                maxAccuracyM = maxAcc, maxSpeedMps = maxSpeed, stationaryMarginM = margin,
            )
        )
    }

    @Test
    fun `network-grade fix (accuracy over the max) is rejected`() {
        assertTrue(keepPrev(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 8000.0, nearLon, prevLat, 0L))
    }

    @Test
    fun `teleport spike (impossible speed, beyond accuracy circles) is rejected`() {
        // ~73 m in 1 s = 73 m/s > 40 m/s, and 73 m > 10 + 50 m of accuracy radii
        assertTrue(keepPrev(prevAccM = 10.0, prevLon, prevLat, 1_000L, newAccM = 50.0, farLon, prevLat, 2_000L))
    }

    @Test
    fun `plausible fast move (within accuracy circles) is accepted`() {
        // 73 m in 10 s = 7.3 m/s, but distance covered by accuracy radii is not required at low speed
        assertFalse(keepPrev(prevAccM = 60.0, prevLon, prevLat, 1_000L, newAccM = 60.0, farLon, prevLat, 11_000L))
    }

    @Test
    fun `stationary jump beyond both accuracy circles is rejected when not moving`() {
        // ~73 m apart with 10 m + 10 m circles + 10 m margin: artefact while stationary
        assertTrue(keepPrev(prevAccM = 10.0, prevLon, prevLat, 0L, newAccM = 10.0, farLon, prevLat, 1_000L, moving = false))
    }

    private fun featureAt(lon: Double, lat: Double, acc: Double?, ts: String): String {
        val accJson = if (acc == null) "null" else acc.toString()
        return """{"type":"Feature","geometry":{"type":"Point","coordinates":[$lon,$lat]},"properties":{"timestamp":"$ts","accuracy_m":$accJson,"provider":"gps"}}"""
    }

    private fun displayed(prev: String?, fresh: String) = PositionPolicy.displayedCurrent(
        prev, fresh,
        maxAccuracyM = maxAcc, maxSpeedMps = maxSpeed, stationaryMarginM = margin,
    )

    @Test
    fun `displayedCurrent - better fix is displayed as-is`() {
        val prev = featureAt(prevLon, prevLat, 45.0, "2026-11-29T12:00:00.000Z")
        val fresh = featureAt(nearLon, prevLat, 15.0, "2026-11-29T12:05:00.000Z")
        org.junit.Assert.assertEquals(fresh, displayed(prev, fresh))
    }

    @Test
    fun `displayedCurrent - kept point is re-stamped with the replaced fix datetime, own timestamp unchanged`() {
        val prev = featureAt(prevLon, prevLat, 15.0, "2026-11-29T12:00:00.000Z")
        val fresh = featureAt(nearLon, prevLat, 45.0, "2026-11-29T12:05:00.000Z") // worse, previous inside its circle
        val cur = org.json.JSONObject(displayed(prev, fresh))
        val props = cur.getJSONObject("properties")
        // Replaced (fresh) fix's datetime is exposed for display…
        org.junit.Assert.assertEquals("2026-11-29T12:05:00.000Z", props.getString(PositionPolicy.PROP_REPLACED_TIMESTAMP))
        // …but the point's own timestamp and coordinates stay those of the kept point.
        org.junit.Assert.assertEquals("2026-11-29T12:00:00.000Z", props.getString("timestamp"))
        org.junit.Assert.assertEquals(prevLon, cur.getJSONObject("geometry").getJSONArray("coordinates").getDouble(0), 1e-9)
        org.junit.Assert.assertEquals(15.0, props.getDouble("accuracy_m"), 1e-9)
        org.junit.Assert.assertEquals("2026-11-29T12:05:00.000Z", PositionPolicy.displayTimestamp(props))
    }

    @Test
    fun `displayedCurrent - no previous point displays the fresh fix`() {
        val fresh = featureAt(nearLon, prevLat, 15.0, "2026-11-29T12:05:00.000Z")
        org.junit.Assert.assertEquals(fresh, displayed(null, fresh))
    }

    @Test
    fun `displayTimestamp falls back to the point's own timestamp`() {
        val p = org.json.JSONObject(featureAt(prevLon, prevLat, 15.0, "2026-11-29T12:00:00.000Z")).getJSONObject("properties")
        org.junit.Assert.assertEquals("2026-11-29T12:00:00.000Z", PositionPolicy.displayTimestamp(p))
    }

}
