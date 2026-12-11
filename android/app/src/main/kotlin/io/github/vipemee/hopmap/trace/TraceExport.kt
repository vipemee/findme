package io.github.vipemee.hopmap.trace

import io.github.vipemee.hopmap.store.TraceStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.Writer

/**
 * F4-5: the traces of the diagnostic export, lighter and still importable by the existing tools
 * (the desktop viewer and the replay tests read `traceFiltered` and `traceRaw` as arrays of GeoJSON
 * Features with `properties.timestamp`, `accuracy_m`, `movement`...: the KEYS ARE UNCHANGED).
 *
 * - FILTERED trace simplified by default (Douglas-Peucker, tolerance in metres), but the points that
 *   explain the trace are always kept: both ends of a time gap, points with a `gap_movement`, events.
 * - Coordinates rounded to 6 decimals (about 0.1 m), accuracy to 0.1 m, speed to 0.01 m/s.
 * - No indentation inside the arrays: one compact Feature per line.
 * - RAW trace only on request, with a size estimate.
 * Pure (no Android classes besides org.json). Thresholds are user settings passed by the caller.
 */
object TraceExport {

    /** Rounds coordinates and a few numeric properties; returns a new object, the input is untouched. */
    fun compact(f: JSONObject): JSONObject {
        val o = JSONObject(f.toString())
        val g = o.optJSONObject("geometry")
        val c = g?.optJSONArray("coordinates")
        if (c != null && c.length() >= 2) {
            val rounded = JSONArray()
            for (i in 0 until c.length()) rounded.put(if (i < 2) round(c.optDouble(i), 6) else c.opt(i))
            g.put("coordinates", rounded)
        }
        val p = o.optJSONObject("properties")
        if (p != null) {
            roundProp(p, "accuracy_m", 1)
            roundProp(p, "speed_mps", 2)
            roundProp(p, "bearing_deg", 0)
        }
        return o
    }

    private fun roundProp(p: JSONObject, key: String, decimals: Int) {
        if (!p.has(key) || p.isNull(key)) return
        val v = p.optDouble(key, Double.NaN)
        if (!v.isNaN()) p.put(key, if (decimals == 0) Math.round(v).toDouble() else round(v, decimals))
    }

    private fun round(v: Double, decimals: Int): Double {
        var m = 1.0
        repeat(decimals) { m *= 10.0 }
        return Math.round(v * m) / m
    }

    /**
     * Simplified copy of a time-ordered feature list. Always kept: first and last, both sides of a
     * time gap longer than [keepGapMs], features with a `gap_movement` or `gap_reason` property, features without a
     * position (events) and `provisional` or `rejected` ones. [toleranceM] <= 0 keeps everything.
     */
    fun thinFiltered(features: List<JSONObject>, toleranceM: Double, keepGapMs: Long): List<JSONObject> {
        if (toleranceM <= 0.0 || features.size <= 2) return features
        val n = features.size
        val forced = BooleanArray(n)
        forced[0] = true
        forced[n - 1] = true
        var prevTime = Long.MIN_VALUE
        for (i in 0 until n) {
            val f = features[i]
            val props = f.optJSONObject("properties")
            if (f.isNull("geometry") || props?.has("gap_movement") == true || props?.has("gap_reason") == true || props?.has("provisional") == true || props?.has("rejected") == true) forced[i] = true
            val t = TraceStore.parseTs(props?.optString("timestamp", "") ?: "")
            if (t != null) {
                if (prevTime != Long.MIN_VALUE && t - prevTime > keepGapMs) { forced[i] = true; if (i > 0) forced[i - 1] = true }
                prevTime = t
            }
        }
        val out = ArrayList<JSONObject>()
        var start = 0
        for (i in 1 until n) {
            if (!forced[i] && i != n - 1) continue
            // Simplify the run between two forced features.
            val run = features.subList(start, i + 1)
            val pts = run.map { pointOf(it) }
            if (pts.all { it != null }) {
                val kept = TraceGeometry.simplify(pts.map { it!! }, toleranceM)
                val keptSet = java.util.IdentityHashMap<TraceGeometry.P, Boolean>()
                for (k in kept) keptSet[k] = true
                for (j in run.indices) if (j == 0 && start != 0) continue else if (keptSet.containsKey(pts[j])) out.add(run[j])
            } else {
                for (j in run.indices) if (!(j == 0 && start != 0)) out.add(run[j])
            }
            start = i
        }
        return out
    }

    private fun pointOf(f: JSONObject): TraceGeometry.P? {
        if (f.isNull("geometry")) return null
        val c = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
        if (c.length() < 2) return null
        return TraceGeometry.P(c.getDouble(1), c.getDouble(0), 0.0)
    }

    /** Writes `"key": [` + one compact Feature per line + `]` (no leading or trailing comma). */
    fun writeArray(w: Writer, key: String, features: List<JSONObject>) {
        w.write("  ")
        w.write(JSONObject.quote(key))
        w.write(": [")
        features.forEachIndexed { i, f ->
            w.write(if (i == 0) "\n    " else ",\n    ")
            w.write(compact(f).toString())
        }
        w.write(if (features.isEmpty()) "]" else "\n  ]")
    }

    /**
     * Writes [head] (pretty printed) with the optional trace arrays appended as the last members of
     * the same JSON object.
     */
    fun writeReport(w: Writer, head: JSONObject, arrays: List<Pair<String, List<JSONObject>>>) {
        val text = head.toString(2)
        val body = text.substring(0, text.lastIndexOf('}')).trimEnd()
        w.write(body)
        for ((key, list) in arrays) {
            w.write(if (body.endsWith("{")) "\n" else ",\n")
            writeArray(w, key, list)
        }
        w.write("\n}\n")
    }

    /** Estimated size in bytes of [count] features of an average compact size [avgBytes]. */
    fun estimateBytes(count: Int, avgBytes: Int): Long = count.toLong() * (avgBytes + 6)

    /** Average compact size (bytes) of the sampled features; 0 when there is none. */
    fun averageBytes(sample: List<JSONObject>): Int =
        if (sample.isEmpty()) 0 else sample.sumOf { compact(it).toString().length } / sample.size
}
