package io.github.vipemee.hopmap.location

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.util.LogFile
import org.json.JSONObject

/**
 * F2 + F8: runtime wrapper of [PositionAcceptance]. Loads the thresholds from the settings and
 * the rule's state from the persisted prefs (the foreground service, the daemon and the map
 * share it), judges a GeoJSON fix and, when [commit] is true, advances and saves the state.
 *
 * Callers: a rejected fix stays in the RAW trace only (see [markRaw]); it is not added to the
 * filtered trace, not shown as the current position, not published, not queued for upload.
 */
object PositionGate {

    private const val TAG = "PositionGate"

    /** Property added to a RAW point when the rule rejected it (the reason, for debugging). */
    const val PROP_REJECTED = "rejected"

    fun paramsOf(context: Context) = PositionAcceptance.Params(
        maxAccuracyM = SecureStore.loadMaxAccuracyM(context),
        maxSpeedMps = SecureStore.loadMaxSpeedMps(context),
        nonGpsMaxSpeedMps = SecureStore.loadNonGpsMaxSpeedMps(context),
        gpsGuardMs = SecureStore.loadGpsGuardMs(context),
        staleRepeatMs = SecureStore.loadStaleRepeatMs(context),
        duplicateWindowMs = SecureStore.loadDuplicateWindowMs(context),
        duplicateDistM = SecureStore.loadDuplicateDistM(context).toDouble(),
        outOfOrderToleranceMs = SecureStore.loadOutOfOrderToleranceMs(context),
    )

    /**
     * Judges [geojson]. [movement] defaults to the "movement" property stamped on the point,
     * else the persisted movement class. Unparsable points are rejected as coarse.
     */
    @Synchronized
    fun check(context: Context, geojson: String, movement: String? = null, commit: Boolean = true): PositionAcceptance.Verdict {
        val o = try { JSONObject(geojson) } catch (e: Exception) { return PositionAcceptance.Verdict.REJECT_COARSE }
        val fix = parse(o) ?: return PositionAcceptance.Verdict.REJECT_COARSE
        val label = movement ?: o.optJSONObject("properties")?.optString("movement", "")?.ifEmpty { null }
            ?: SecureStore.loadMovementClass(context)
        val state = stateFromJson(SecureStore.loadAcceptanceState(context))
        val verdict = PositionAcceptance.evaluate(state, fix, MovementState.fromLabel(label), paramsOf(context))
        if (!verdict.accepted) {
            // Counts and reasons only, never coordinates.
            LogFile.log(TAG, "fix not accepted: ${verdict.name} provider=${o.optJSONObject("properties")?.optString("provider")} acc=${fix.accM} state=$label")
        }
        if (commit) SecureStore.saveAcceptanceState(context, stateToJson(PositionAcceptance.advance(state, fix, verdict)))
        return verdict
    }

    /** The RAW copy of a rejected point: same content plus the reason. */
    fun markRaw(geojson: String, verdict: PositionAcceptance.Verdict): String {
        if (verdict.accepted) return geojson
        return try {
            val o = JSONObject(geojson)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            p.put(PROP_REJECTED, verdict.name.removePrefix("REJECT_").lowercase())
            o.toString()
        } catch (e: Exception) {
            geojson
        }
    }

    fun parse(geojson: String): PositionAcceptance.Fix? =
        try { parse(JSONObject(geojson)) } catch (e: Exception) { null }

    fun parse(o: JSONObject): PositionAcceptance.Fix? {
        return try {
            if (o.isNull("geometry")) return null
            val c = o.getJSONObject("geometry").getJSONArray("coordinates")
            val p = o.optJSONObject("properties") ?: return null
            val t = io.github.vipemee.hopmap.store.TraceStore.parseTs(p.optString("timestamp", "")) ?: return null
            val acc = p.optDouble("accuracy_m", Double.NaN).takeIf { !it.isNaN() }?.toFloat()
            val gps = p.optString("provider", "") == "gps" && !p.optBoolean("reused_last_known", false)
            PositionAcceptance.Fix(c.getDouble(1), c.getDouble(0), t, acc, gps)
        } catch (e: Exception) {
            null
        }
    }

    // --- persisted state (JSON) ---

    private fun fixToJson(f: PositionAcceptance.Fix?): Any =
        if (f == null) JSONObject.NULL else JSONObject()
            .put("lat", f.lat).put("lon", f.lon).put("t", f.timeMs)
            .put("acc", f.accM?.toDouble() ?: JSONObject.NULL).put("gps", f.gps)

    private fun fixFromJson(o: JSONObject?): PositionAcceptance.Fix? =
        if (o == null) null else PositionAcceptance.Fix(
            o.getDouble("lat"), o.getDouble("lon"), o.getLong("t"),
            if (o.isNull("acc")) null else o.getDouble("acc").toFloat(), o.optBoolean("gps", false),
        )

    fun stateToJson(s: PositionAcceptance.State): String =
        JSONObject().put("last", fixToJson(s.last)).put("lastGpsMs", s.lastGpsMs).put("nonGps", fixToJson(s.nonGps)).toString()

    fun stateFromJson(json: String?): PositionAcceptance.State {
        if (json.isNullOrEmpty()) return PositionAcceptance.State()
        return try {
            val o = JSONObject(json)
            PositionAcceptance.State(fixFromJson(o.optJSONObject("last")), o.optLong("lastGpsMs", 0L), fixFromJson(o.optJSONObject("nonGps")))
        } catch (e: Exception) {
            PositionAcceptance.State()
        }
    }
}
