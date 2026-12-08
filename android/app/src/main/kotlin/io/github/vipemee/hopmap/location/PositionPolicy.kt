package io.github.vipemee.hopmap.location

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

    /**
     * Property set on a kept (reused) displayed point: datetime of the fresh fix that was
     * replaced by the kept point (the phone did not move, or the new fix was less accurate).
     * Displays show this instead of the point's own (stale) timestamp.
     */
    const val PROP_REPLACED_TIMESTAMP = "replaced_timestamp"

    /** A2-6: on a heartbeat, the time of the last REAL fix (the datetime shown is "last seen"). */
    const val PROP_LAST_FIX_TS = "last_fix_ts"

    /**
     * The GeoJSON to DISPLAY as the current position: the fresh fix, unless the policy keeps
     * the previous point — in which case the previous point is reused but stamped with the
     * REPLACED (fresh) fix's datetime in [PROP_REPLACED_TIMESTAMP], so the trace and the live
     * display show when the last fresh measurement arrived instead of the stale time of the
     * kept coordinates. The point's own timestamp is left unchanged (the raw/filtered join
     * by timestamp stays valid).
     */
    fun displayedCurrent(
        context: android.content.Context,
        previousGeoJson: String?,
        freshGeoJson: String,
        moving: Boolean = true,
    ): String {
        val result = displayedCurrent(
            previousGeoJson, freshGeoJson, moving,
            maxAccuracyM = io.github.vipemee.hopmap.auth.SecureStore.loadMaxAccuracyM(context).toDouble(),
            maxSpeedMps = io.github.vipemee.hopmap.auth.SecureStore.loadMaxSpeedMps(context).toDouble(),
            stationaryMarginM = io.github.vipemee.hopmap.auth.SecureStore.loadStationaryMarginM(context).toDouble(),
        )
        // Kept (reused) point: it already gets the fresh fix's datetime — refresh its
        // motion type too, so the displayed icon reflects the LATEST movement check.
        if (result == freshGeoJson) return result
        return try {
            val o = JSONObject(result)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            p.put("movement", io.github.vipemee.hopmap.auth.SecureStore.loadMovementClass(context))
            o.toString()
        } catch (e: Exception) {
            result
        }
    }

    /** GeoJSON variant of [displayedCurrent] (org.json is available on Android). */
    fun displayedCurrent(
        previousGeoJson: String?,
        freshGeoJson: String,
        moving: Boolean = true,
        maxAccuracyM: Double,
        maxSpeedMps: Double,
        stationaryMarginM: Double,
    ): String {
        if (previousGeoJson.isNullOrEmpty()) return freshGeoJson
        if (!keepPrevious(previousGeoJson, freshGeoJson, moving, maxAccuracyM, maxSpeedMps, stationaryMarginM)) {
            return freshGeoJson
        }
        return try {
            val kept = JSONObject(previousGeoJson)
            val replacedTs = JSONObject(freshGeoJson).optJSONObject("properties")?.optString("timestamp", "") ?: ""
            if (replacedTs.isNotEmpty()) {
                kept.optJSONObject("properties")?.put(PROP_REPLACED_TIMESTAMP, replacedTs)
            }
            kept.toString()
        } catch (e: Exception) {
            previousGeoJson
        }
    }

    /** The datetime to display for a point: the replaced (fresh) fix's time when kept, else its own. */
    fun displayTimestamp(properties: JSONObject?): String {
        val replaced = properties?.optString(PROP_REPLACED_TIMESTAMP, "") ?: ""
        return if (replaced.isNotEmpty()) replaced else properties?.optString("timestamp", "") ?: ""
    }

    /** Epoch ms of a GeoJSON point's displayed datetime (replaced_timestamp when kept, else its own); 0 when unparseable. */
    fun timestampMs(geojson: String): Long {
        return try {
            val p = JSONObject(geojson).optJSONObject("properties")
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                .parse(displayTimestamp(p))?.time ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * Runtime variant: reads the thresholds from the user settings (AGENTS.md rule:
     * never hardcoded constants) and delegates to the pure GeoJSON variant.
     */
    fun keepPrevious(
        context: android.content.Context,
        previousGeoJson: String?,
        freshGeoJson: String,
        moving: Boolean = true,
    ): Boolean = keepPrevious(
        previousGeoJson, freshGeoJson, moving,
        maxAccuracyM = io.github.vipemee.hopmap.auth.SecureStore.loadMaxAccuracyM(context).toDouble(),
        maxSpeedMps = io.github.vipemee.hopmap.auth.SecureStore.loadMaxSpeedMps(context).toDouble(),
        stationaryMarginM = io.github.vipemee.hopmap.auth.SecureStore.loadStationaryMarginM(context).toDouble(),
    )

    /** GeoJSON variant used at runtime (org.json is available on Android). */
    fun keepPrevious(
        previousGeoJson: String?,
        freshGeoJson: String,
        moving: Boolean = true,
        maxAccuracyM: Double,
        maxSpeedMps: Double,
        stationaryMarginM: Double,
    ): Boolean {
        if (previousGeoJson.isNullOrEmpty()) return false
        return try {
            val prev = JSONObject(previousGeoJson)
            val fresh = JSONObject(freshGeoJson)
            keepPrevious(
                prevAccM = accuracyM(prev),
                prevLon = coordLon(prev), prevLat = coordLat(prev),
                prevTimeMs = timeMs(prev),
                newAccM = accuracyM(fresh),
                newLon = coordLon(fresh), newLat = coordLat(fresh),
                newTimeMs = timeMs(fresh),
                moving = moving,
                maxAccuracyM = maxAccuracyM,
                maxSpeedMps = maxSpeedMps,
                stationaryMarginM = stationaryMarginM,
            )
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Pure variant (unit-testable, no org.json):
     * true if the previous position should stay the displayed one — previous accuracy
     * strictly better AND previous point within the new fix's accuracy circle.
     * The AGE of the previous point is irrelevant to this decision.
     * All thresholds are user settings passed by the caller (AGENTS.md rule).
     */
    fun keepPrevious(
        prevAccM: Double?, prevLon: Double, prevLat: Double, prevTimeMs: Long,
        newAccM: Double?, newLon: Double, newLat: Double, newTimeMs: Long,
        moving: Boolean = true,
        maxAccuracyM: Double,
        maxSpeedMps: Double,
        stationaryMarginM: Double,
    ): Boolean {
        if (newAccM != null && newAccM > maxAccuracyM) {
            io.github.vipemee.hopmap.util.LogFile.log("PositionPolicy", "reject: newAcc=$newAccM > $maxAccuracyM m")
            return true
        }
        if (prevAccM == null || newAccM == null) return false
        val d = distanceM(prevLon, prevLat, newLon, newLat)
        // Stationary phone (accelerometer): a jump beyond both accuracy circles is an artefact
        // of the fused provider with a capped/wrong accuracy — navigation apps filter these via
        // sensor fusion; we use the movement detector as the fusion signal.
        if (!moving && d > prevAccM + newAccM + stationaryMarginM) {
            io.github.vipemee.hopmap.util.LogFile.log("PositionPolicy", "reject stationary jump: dist=${"%.0f".format(d)}m acc=${prevAccM}+${newAccM}")
            return true
        }
        if (newAccM <= prevAccM) return false // new fix at least as good
        if (newTimeMs > prevTimeMs) {
            val dt = (newTimeMs - prevTimeMs) / 1000.0
            val speed = d / dt
            if (speed > maxSpeedMps && d > prevAccM + newAccM) {
                io.github.vipemee.hopmap.util.LogFile.log("PositionPolicy", "reject teleport: dist=${"%.0f".format(d)}m speed=${"%.0f".format(speed)}m/s")
                return true
            }
        }
        val keep = d <= newAccM
        io.github.vipemee.hopmap.util.LogFile.log("PositionPolicy", "keepPrevious=$keep prevAcc=$prevAccM newAcc=$newAccM dist=${"%.1f".format(d)}m")
        return keep
    }

    private fun coordLon(f: JSONObject) = f.getJSONObject("geometry").getJSONArray("coordinates").getDouble(0)
    private fun coordLat(f: JSONObject) = f.getJSONObject("geometry").getJSONArray("coordinates").getDouble(1)

    private fun accuracyM(f: JSONObject): Double? =
        f.optJSONObject("properties")?.optDouble("accuracy_m", Double.NaN)
            ?.takeIf { !it.isNaN() && it > 0 }

    private fun timeMs(f: JSONObject): Long =
        try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                .parse(f.optJSONObject("properties")?.optString("timestamp", "") ?: "")?.time
                ?: 0L
        } catch (e: Exception) {
            0L
        }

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
