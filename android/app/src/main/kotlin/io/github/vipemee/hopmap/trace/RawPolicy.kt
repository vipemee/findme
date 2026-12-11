package io.github.vipemee.hopmap.trace

import org.json.JSONObject

/**
 * F4-4: what the RAW trace keeps. Pure rules (no Android classes), thresholds are user settings:
 * coarse measurements (accuracy above the limit) are counted, not stored; the raw trace is purged
 * after its own, shorter retention.
 */
object RawPolicy {

    /**
     * True when [geojson] is a measurement worse than [maxAccuracyM]. Events (no geometry), points
     * without an accuracy and unparsable text are never coarse: they are stored as before.
     */
    fun isCoarse(geojson: String, maxAccuracyM: Float): Boolean {
        if (maxAccuracyM <= 0f) return false
        return try {
            val o = JSONObject(geojson)
            if (o.isNull("geometry")) return false
            val acc = o.optJSONObject("properties")?.optDouble("accuracy_m", Double.NaN) ?: return false
            !acc.isNaN() && acc > maxAccuracyM
        } catch (e: Exception) {
            false
        }
    }

    /** Retention (days) of the raw trace: its own setting, never longer than the trace retention; 0 = unlimited. */
    fun retentionDays(traceRetentionDays: Int, rawRetentionDays: Int): Int = when {
        rawRetentionDays <= 0 -> traceRetentionDays
        traceRetentionDays <= 0 -> rawRetentionDays
        else -> minOf(traceRetentionDays, rawRetentionDays)
    }
}
