package io.github.vipemee.hopmap.location

/**
 * F3-2: duty-cycling of the continuous GNSS request used in vehicle state (pure, unit-tested).
 *
 * The request used to stay open at the base interval (5 s) for the whole vehicle state, also in a
 * traffic jam or at a red light. Two reductions that keep the F2 acceptance rule untouched (every fix
 * that arrives still goes through [PositionGate]):
 *  - STEADY: when the last [Params.window] fixes have a steady speed (within [Params.steadyBandMps])
 *    and a steady heading (within [Params.steadyBearingDeg]) the request is relaxed to
 *    [Params.steadyMs] (default 10 s). Any change of speed or heading brings the base interval back
 *    at the next cycle.
 *  - STATIONARY: when no fix moved faster than [Params.stationarySpeedMps] for
 *    [Params.stationaryStopMs] (default 60 s) the request is closed; the regular cycle keeps looking
 *    (one fix per cycle) and re-opens the request when it sees movement again.
 * Every value is a user setting (AGENTS.md).
 */
object GnssDutyCycle {

    class Sample(val speedMps: Float?, val bearingDeg: Float?)

    class Params(
        val relaxEnabled: Boolean = true,
        val steadyMs: Long = 10_000L,
        val window: Int = 6,
        val steadyBandMps: Float = 1.5f,
        val steadyBearingDeg: Float = 10f,
        val stationarySpeedMps: Float = 0.8f,
        val stationaryStopMs: Long = 60_000L,
    )

    private fun bearingDiff(a: Float, b: Float): Float {
        val d = Math.abs(a - b) % 360f
        return if (d > 180f) 360f - d else d
    }

    /** The interval to request now, from the newest [samples] (oldest first). Never below [baseMs]. */
    fun targetIntervalMs(samples: List<Sample>, baseMs: Long, p: Params): Long {
        if (!p.relaxEnabled || p.steadyMs <= baseMs || p.window < 2 || samples.size < p.window) return baseMs
        val last = samples.takeLast(p.window)
        val speeds = last.map { it.speedMps ?: return baseMs }
        val bearings = last.map { it.bearingDeg ?: return baseMs }
        if (speeds.maxOrNull()!! - speeds.minOrNull()!! > p.steadyBandMps) return baseMs
        if (speeds.average() < p.stationarySpeedMps) return baseMs // not really moving: handled by the stationary rule
        val ref = bearings.last()
        if (bearings.any { bearingDiff(it, ref) > p.steadyBearingDeg }) return baseMs
        return p.steadyMs
    }

    /** True when the request should be closed: nothing moved faster than the threshold for [Params.stationaryStopMs]. */
    fun shouldStopStationary(lastMovingAtMs: Long, nowMs: Long, p: Params): Boolean =
        p.relaxEnabled && lastMovingAtMs > 0L && nowMs - lastMovingAtMs >= p.stationaryStopMs

    /** A regular-cycle fix re-opens a request closed by the stationary rule when it shows movement. */
    fun movedAgain(speedMps: Float?, p: Params): Boolean = speedMps != null && speedMps >= p.stationarySpeedMps
}
