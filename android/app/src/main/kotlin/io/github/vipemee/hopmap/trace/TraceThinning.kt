package io.github.vipemee.hopmap.trace

import io.github.vipemee.hopmap.location.PositionFilter
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * F4-3: thins the stored FILTERED trace in vehicle state. A point is stored when the path turned by
 * more than [Params.turnDeg] at the held-back point, or when [Params.minDistM] was travelled since the
 * last stored point, or when [Params.maxHoldMs] elapsed; the points in between are dropped.
 *
 * The newest accepted point is always HELD BACK (the pending tail): the history (stored trace and
 * upload queue) only receives final points (F9-5). The current position (pos.bin, "last position")
 * is not affected: callers keep it current at every fix. Leaving the vehicle state flushes the tail.
 *
 * Pure (no Android classes). Every threshold is a user setting passed in [Params].
 */
object TraceThinning {

    class Params(
        /** Distance (m) travelled since the last stored point that stores the newest point; 0 switches thinning off. */
        val minDistM: Double,
        /** Change of direction (degrees) at the held-back point that stores it as a corner. */
        val turnDeg: Double,
        /** Shortest segment (m) on each side for a direction change to count (GPS noise at crawl speed). */
        val minSegmentM: Double,
        /** A point is stored at least this often (ms) while thinning. */
        val maxHoldMs: Long,
    ) {
        val enabled: Boolean get() = minDistM > 0.0
    }

    class Pt(val lat: Double, val lon: Double, val timeMs: Long, val json: String)

    /** [last] = last stored point; [pending] = newest accepted point not stored yet. */
    class State(val last: Pt? = null, val pending: Pt? = null)

    class Out(val store: List<Pt>, val state: State)

    /** Offers a newly accepted point (newest so far). [vehicle] = the movement state is vehicle. */
    fun offer(s: State, p: Pt, vehicle: Boolean, params: Params): Out {
        if (!params.enabled || !vehicle || s.last == null) {
            // Not thinning (or the very first point): the tail becomes final, the new point is stored.
            val out = ArrayList<Pt>(2)
            s.pending?.let { out.add(it) }
            out.add(p)
            return Out(out, State(last = p, pending = null))
        }
        var last: Pt = s.last!!
        var pending = s.pending
        val out = ArrayList<Pt>(2)
        if (pending != null && turned(last, pending, p, params)) {
            out.add(pending)
            last = pending
            pending = null
        }
        return if (dist(last, p) >= params.minDistM || p.timeMs - last.timeMs >= params.maxHoldMs) {
            out.add(p)
            Out(out, State(last = p, pending = null))
        } else {
            Out(out, State(last = last, pending = p))
        }
    }

    /** The held-back point as final (leaving the recording, end of the trip). */
    fun flush(s: State): Out = Out(listOfNotNull(s.pending), State(last = s.pending ?: s.last, pending = null))

    private fun dist(a: Pt, b: Pt) = PositionFilter.distanceM(a.lat, a.lon, b.lat, b.lon)

    private fun bearing(a: Pt, b: Pt): Double {
        val dLon = Math.toRadians(b.lon - a.lon)
        val la = Math.toRadians(a.lat)
        val lb = Math.toRadians(b.lat)
        val y = sin(dLon) * cos(lb)
        val x = cos(la) * sin(lb) - sin(la) * cos(lb) * cos(dLon)
        return (Math.toDegrees(atan2(y, x)) + 360.0) % 360.0
    }

    private fun turned(last: Pt, mid: Pt, next: Pt, params: Params): Boolean {
        if (dist(last, mid) < params.minSegmentM || dist(mid, next) < params.minSegmentM) return false
        val d = abs(bearing(last, mid) - bearing(mid, next)) % 360.0
        return (if (d > 180.0) 360.0 - d else d) > params.turnDeg
    }

    // --- persistence (JSON) ---

    private fun ptJson(p: Pt?): Any = if (p == null) JSONObject.NULL else JSONObject().put("la", p.lat).put("lo", p.lon).put("t", p.timeMs).put("j", p.json)

    private fun ptFrom(o: JSONObject?): Pt? = if (o == null) null else Pt(o.getDouble("la"), o.getDouble("lo"), o.getLong("t"), o.optString("j", ""))

    fun toJson(s: State): String = JSONObject().put("last", ptJson(s.last)).put("pending", ptJson(s.pending)).toString()

    fun fromJson(json: String?): State {
        if (json.isNullOrEmpty()) return State()
        return try {
            val o = JSONObject(json)
            State(ptFrom(o.optJSONObject("last")), ptFrom(o.optJSONObject("pending")))
        } catch (e: Exception) {
            State()
        }
    }
}
