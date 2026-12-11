package io.github.vipemee.hopmap.sync

import org.json.JSONArray
import org.json.JSONObject

/**
 * F9-3: what may leave the phone inside a sealed envelope (viewer copy base and deltas, account
 * backup). Pure (org.json only), unit-tested. See docs/UPLOAD-LAYOUT.md.
 *
 * Rules: only the FILTERED trace; never a `raw` key; never a point flagged `rejected` or
 * `provisional`, nor a fix less accurate than the acceptance limit (defence in depth: the filtered
 * trace should already hold accepted points only, but traces written before F2 may not).
 */
object UploadEnvelope {

    const val KIND_TRACE = "hopmap-trace"
    const val KIND_DELTA = "hopmap-trace-delta"

    /** True if [f] may be uploaded: an event (no geometry) or an accepted, precise position. */
    fun uploadable(f: JSONObject, maxAccuracyM: Double): Boolean {
        val p = f.optJSONObject("properties") ?: return false
        if (p.has("rejected")) return false
        if (p.optBoolean("provisional", false)) return false
        if (f.isNull("geometry")) return true // trace event (movement state change...)
        val acc = p.optDouble("accuracy_m", Double.NaN)
        if (!acc.isNaN() && acc > maxAccuracyM) return false
        return true
    }

    private fun tsOf(f: JSONObject): String = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""

    /**
     * The uploadable filtered trace: [trace] (the phone's filtered trace) plus the displayed
     * current position [current], one entry per timestamp, sorted by time, every non-uploadable
     * point dropped. When [afterTs] is not null only points strictly after it are kept (delta).
     */
    fun filtered(trace: JSONArray, current: JSONObject?, maxAccuracyM: Double, afterTs: String? = null): JSONArray {
        val map = sortedMapOf<String, JSONObject>()
        fun add(f: JSONObject) {
            val ts = tsOf(f)
            if (ts.isEmpty()) return
            if (afterTs != null && ts <= afterTs) return
            if (!uploadable(f, maxAccuracyM)) return
            map[ts] = f
        }
        for (i in 0 until trace.length()) trace.optJSONObject(i)?.let { add(it) }
        current?.let { add(it) }
        return JSONArray(map.values.toList())
    }

    /** v2 sealed envelope WITHOUT any raw trace. [baseId] (epoch ms as text) is set for the delta-capable base. */
    fun base(filtered: JSONArray, exportedAt: String, baseId: String? = null): JSONObject =
        JSONObject()
            .put("v", 2)
            .put("kind", KIND_TRACE)
            .put("exportedAt", exportedAt)
            .apply { if (baseId != null) put("baseId", baseId) }
            .put("filtered", filtered)

    fun delta(filtered: JSONArray, exportedAt: String, baseId: String, seq: Long): JSONObject =
        JSONObject()
            .put("v", 3)
            .put("kind", KIND_DELTA)
            .put("baseId", baseId)
            .put("seq", seq)
            .put("exportedAt", exportedAt)
            .put("filtered", filtered)

    /** True if the envelope or any nested object carries a `raw` key (used by the guard and the tests). */
    fun containsRaw(o: Any?): Boolean = when (o) {
        is JSONObject -> o.keys().asSequence().any { it == "raw" || containsRaw(o.opt(it)) }
        is JSONArray -> (0 until o.length()).any { containsRaw(o.opt(it)) }
        else -> false
    }
}
