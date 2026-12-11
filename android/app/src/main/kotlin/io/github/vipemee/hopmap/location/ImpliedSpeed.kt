package io.github.vipemee.hopmap.location

import kotlin.math.max

/**
 * F11: speed implied by the distance and time between successive GOOD GPS fixes.
 *
 * Only good fixes enter the window (accuracy below [Params.maxAccM], real GPS, accepted by the F2
 * rule): a rejected or non-GPS fix never feeds the movement state, so the F2 filter and the state
 * machine cannot feed each other. A displacement that stays inside the accuracy circles of the two
 * fixes is GPS jitter, not movement: it counts as speed 0.
 *
 * Pure (no Android classes), every threshold is in [Params] (AGENTS.md rule: user settings).
 */
object ImpliedSpeed {

    data class Good(val lat: Double, val lon: Double, val timeMs: Long, val accM: Float)

    data class Params(
        /** A fix with a worse accuracy (m) never enters the window. */
        val maxAccM: Float,
        /** Number of fixes kept in the window; 0 disables the whole feature. */
        val windowSize: Int,
        /** Time between two good fixes above which the interval is a gap (ms). */
        val gapMs: Long,
        /** A gap longer than this (ms) is too uncertain to be classified. */
        val gapMaxSpanMs: Long,
        /** Implied speeds above this (m/s) are teleports and ignored. */
        val maxSpeedMps: Float,
        /** Minimum number of fix pairs before the window speed is trusted as a cross-check. */
        val minPairs: Int,
    )

    data class Evidence(
        /** Window speed (m/s): larger of the median of consecutive pairs and the span speed; null when no pair. */
        val speedMps: Float? = null,
        /** Number of fix pairs behind [speedMps]. */
        val pairs: Int = 0,
        /** Average speed (m/s) over the gap that ends at this fix; null when there was no gap. */
        val gapSpeedMps: Float? = null,
        /** Length of that gap (ms). */
        val gapDurationMs: Long = 0L,
    )

    /** True when [fix] may enter the window (accuracy only; the caller checks GPS and acceptance). */
    fun isGood(accM: Float?, p: Params): Boolean = accM != null && accM > 0f && accM < p.maxAccM

    /** Speed between two fixes; 0 when the displacement is inside the accuracy circles; null when unusable. */
    fun pairSpeed(a: Good, b: Good, p: Params): Float? {
        val dtS = (b.timeMs - a.timeMs) / 1000.0
        if (dtS < 1.0) return null
        val d = PositionFilter.distanceM(a.lat, a.lon, b.lat, b.lon)
        if (d <= a.accM + b.accM) return 0f
        val v = (d / dtS).toFloat()
        return if (v > p.maxSpeedMps) null else v
    }

    /**
     * Adds a good [fix] to [window] and returns the new window plus the evidence.
     * After a gap the window restarts at [fix] (older fixes say nothing about the present).
     */
    fun observe(window: List<Good>, fix: Good, p: Params): Pair<List<Good>, Evidence> {
        if (p.windowSize <= 0) return Pair(emptyList(), Evidence())
        val last = window.lastOrNull()
        if (last != null && fix.timeMs <= last.timeMs) return Pair(window, Evidence()) // out of order: ignore
        if (last != null && fix.timeMs - last.timeMs > p.gapMs) {
            val dt = fix.timeMs - last.timeMs
            val v = if (dt <= p.gapMaxSpanMs) pairSpeed(last, fix, p) else null
            return Pair(listOf(fix), Evidence(gapSpeedMps = v, gapDurationMs = dt))
        }
        val w = (window + fix).takeLast(p.windowSize)
        val speeds = ArrayList<Float>()
        for (i in 1 until w.size) pairSpeed(w[i - 1], w[i], p)?.let { speeds.add(it) }
        if (speeds.isEmpty()) return Pair(w, Evidence())
        speeds.sort()
        val median = if (speeds.size % 2 == 1) speeds[speeds.size / 2] else (speeds[speeds.size / 2 - 1] + speeds[speeds.size / 2]) / 2f
        val span = if (w.size >= 3) pairSpeed(w.first(), w.last(), p) ?: 0f else 0f
        return Pair(w, Evidence(speedMps = max(median, span), pairs = speeds.size))
    }

    /** Class of a gap from its average speed, or null (not stored). Never used to downgrade. */
    fun classifyGap(gapSpeedMps: Float?, vehicleSpeedMps: Float, walkingSpeedMps: Float): String? = when {
        gapSpeedMps == null -> null
        gapSpeedMps >= vehicleSpeedMps -> MovementState.VEHICLE.label
        gapSpeedMps >= walkingSpeedMps -> MovementState.WALKING.label
        else -> null
    }

    // --- persistence (compact JSON array of [lat, lon, timeMs, acc]) ---

    fun toJson(w: List<Good>): String {
        val sb = StringBuilder("[")
        w.forEachIndexed { i, g ->
            if (i > 0) sb.append(',')
            sb.append('[').append(g.lat).append(',').append(g.lon).append(',').append(g.timeMs).append(',').append(g.accM).append(']')
        }
        return sb.append(']').toString()
    }

    fun fromJson(json: String?): List<Good> {
        if (json.isNullOrEmpty()) return emptyList()
        return try {
            val a = org.json.JSONArray(json)
            (0 until a.length()).map {
                val r = a.getJSONArray(it)
                Good(r.getDouble(0), r.getDouble(1), r.getLong(2), r.getDouble(3).toFloat())
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
