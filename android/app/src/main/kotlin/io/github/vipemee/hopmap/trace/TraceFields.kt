package io.github.vipemee.hopmap.trace

import org.json.JSONArray
import org.json.JSONObject

/**
 * F4-1: reads the few fields the trace screen needs straight from the stored JSON text of a feature,
 * without building a JSONObject (org.json needs about 0.3 ms per feature on a phone: 7 s for 24,000
 * points). Only for features written by the app itself (compact `JSONObject.toString()` text); a
 * feature that does not look as expected yields null and is skipped by the geometry.
 */
object TraceFields {

    /** The `timestamp` property text (not `sensor_timestamp` / `replaced_timestamp`), or null. */
    fun timestamp(json: String): String? {
        val k = "\"timestamp\":\""
        val i = json.indexOf(k)
        if (i < 0) return null
        val s = i + k.length
        val e = json.indexOf('"', s)
        return if (e < 0) null else json.substring(s, e)
    }

    /** Position and accuracy of a point feature; null for events (null geometry) and unreadable text. */
    fun position(json: String): TraceGeometry.P? {
        if (json.contains("\"geometry\":null")) return null
        val k = "\"coordinates\":["
        val i = json.indexOf(k)
        if (i < 0) return null
        val s = i + k.length
        val comma = json.indexOf(',', s)
        if (comma < 0) return null
        var end = comma + 1
        while (end < json.length && json[end] != ',' && json[end] != ']') end++
        val lon = json.substring(s, comma).toDoubleOrNull() ?: return null
        val lat = json.substring(comma + 1, end).toDoubleOrNull() ?: return null
        return TraceGeometry.P(lat, lon, number(json, "\"accuracy_m\":") ?: 50.0)
    }

    private fun number(json: String, key: String): Double? {
        val i = json.indexOf(key)
        if (i < 0) return null
        val s = i + key.length
        var e = s
        while (e < json.length && json[e] != ',' && json[e] != '}') e++
        return json.substring(s, e).toDoubleOrNull()?.takeIf { !it.isNaN() }
    }
}

/**
 * The trace of the screen as JSON text rows in time order. A feature is parsed only when one is shown
 * (the timeline), never all at once.
 */
class TraceData(val rows: List<String>) {
    val size: Int get() = rows.size

    /** The feature at [index], or null when out of range or unparsable. */
    fun feature(index: Int): JSONObject? =
        rows.getOrNull(index)?.let { runCatching { JSONObject(it) }.getOrNull() }

    companion object {
        val EMPTY = TraceData(emptyList())

        fun of(points: JSONArray): TraceData =
            TraceData((0 until points.length()).mapNotNull { points.optJSONObject(it)?.toString() })
    }
}
