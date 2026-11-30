package org.findme.app.location

import org.json.JSONObject
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Display policy for the "current position": when a new fix is LESS accurate than the
 * previous one and the previous point lies INSIDE the new fix's accuracy circle, the new
 * point is still recorded in the history but the previous position remains the displayed
 * "current position" (solo pos.bin and shared group pos/<memberId>.bin).
 */
object PositionPolicy {

    /** GeoJSON variant used at runtime (org.json is available on Android). */
    fun keepPrevious(previousGeoJson: String?, freshGeoJson: String): Boolean {
        if (previousGeoJson.isNullOrEmpty()) return false
        return try {
            val prev = JSONObject(previousGeoJson)
            val fresh = JSONObject(freshGeoJson)
            keepPrevious(
                prevAccM = accuracyM(prev),
                prevLon = coordLon(prev), prevLat = coordLat(prev),
                newAccM = accuracyM(fresh),
                newLon = coordLon(fresh), newLat = coordLat(fresh),
            )
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Pure variant (unit-testable, no org.json):
     * true if the previous position should stay the displayed one — previous accuracy
     * strictly better AND previous point within the new fix's accuracy circle.
     */
    fun keepPrevious(
        prevAccM: Double?, prevLon: Double, prevLat: Double,
        newAccM: Double?, newLon: Double, newLat: Double,
    ): Boolean {
        if (prevAccM == null || newAccM == null) return false
        if (newAccM <= prevAccM) return false // new fix at least as good
        val d = distanceM(prevLon, prevLat, newLon, newLat)
        val keep = d <= newAccM
        org.findme.app.util.LogFile.log("PositionPolicy", "keepPrevious=$keep prevAcc=$prevAccM newAcc=$newAccM dist=${"%.1f".format(d)}m")
        return keep
    }

    private fun coordLon(f: JSONObject) = f.getJSONObject("geometry").getJSONArray("coordinates").getDouble(0)
    private fun coordLat(f: JSONObject) = f.getJSONObject("geometry").getJSONArray("coordinates").getDouble(1)

    private fun accuracyM(f: JSONObject): Double? =
        f.optJSONObject("properties")?.optDouble("accuracy_m", Double.NaN)
            ?.takeIf { !it.isNaN() && it > 0 }

    private fun distanceM(aLon: Double, aLat: Double, bLon: Double, bLat: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(bLat - aLat)
        val dLon = Math.toRadians(bLon - aLon)
        val h = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(aLat)) * cos(Math.toRadians(bLat)) *
            sin(dLon / 2) * sin(dLon / 2)
        return 2 * r * asin(sqrt(h))
    }
}
