package io.github.vipemee.hopmap.location

import java.util.concurrent.ThreadLocalRandom

/**
 * Automatic adaptive send interval (ADR 10): the delay before the next cycle is drawn at
 * random within the range of the current movement state (see [MovementStateMachine]):
 * vehicle / walking / stopped presets are user settings (default 15–30 s, 1–2 min, 5–15 min).
 */
object AdaptiveInterval {

    const val VEHICLE_MIN_MS = 15_000L
    const val VEHICLE_MAX_MS = 30_000L
    const val WALKING_MIN_MS = 1 * 60_000L
    const val WALKING_MAX_MS = 2 * 60_000L
    const val STOPPED_MIN_MS = 5 * 60_000L
    const val STOPPED_MAX_MS = 15 * 60_000L

    /** Selectable frequency presets (label resource + min/max delay). */
    val PRESETS: List<Triple<Int, Long, Long>> = listOf(
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_15_30s, 15_000L, 30_000L),
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_30_60s, 30_000L, 60_000L),
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_1_2min, 60_000L, 120_000L),
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_2_5min, 120_000L, 300_000L),
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_5_15min, 300_000L, 900_000L),
        Triple(io.github.vipemee.hopmap.R.string.interval_preset_15_30min, 900_000L, 1_800_000L),
    )

    /** Per-condition ranges, chosen by the user in Settings (indices into [PRESETS]). */
    data class Ranges(val vehicleIdx: Int, val walkingIdx: Int, val stoppedIdx: Int) {
        fun vehicle() = PRESETS[vehicleIdx.coerceIn(PRESETS.indices)]
        fun walking() = PRESETS[walkingIdx.coerceIn(PRESETS.indices)]
        fun stopped() = PRESETS[stoppedIdx.coerceIn(PRESETS.indices)]
    }

    val DEFAULT_RANGES = Ranges(vehicleIdx = 0, walkingIdx = 2, stoppedIdx = 4)

    /**
     * Next delay before the next cycle, drawn at random within the movement state's range.
     * The state (STOPPED / WALKING / VEHICLE) comes from the [MovementStateMachine], which
     * combines GPS speed and the accelerometer with asymmetric hysteresis.
     */
    fun next(
        state: MovementState,
        ranges: Ranges = DEFAULT_RANGES,
    ): Long {
        val r = ThreadLocalRandom.current()
        val range = when (state) {
            MovementState.VEHICLE -> ranges.vehicle()
            MovementState.WALKING -> ranges.walking()
            MovementState.STOPPED -> ranges.stopped()
        }
        return r.nextLong(range.second, range.third + 1)
    }

    /**
     * A2-2: the state whose interval schedules the next cycle. While an UPGRADE is pending
     * (candidate faster than the confirmed state, e.g. a trip starting), the next fix comes at
     * the candidate's pace, so the move is confirmed within a minute or two instead of after a
     * whole stopped interval (5–15 min). A pending downgrade keeps the current, faster pace.
     */
    fun effectiveState(state: MovementState, candidate: MovementState?): MovementState =
        if (candidate != null && candidate.ordinal > state.ordinal) candidate else state

    /** Runtime variant: presets read from the user settings (AGENTS.md rule), candidate-aware. */
    fun next(
        context: android.content.Context,
        state: MovementState,
        ranges: Ranges = DEFAULT_RANGES,
    ): Long {
        val candidate = io.github.vipemee.hopmap.auth.SecureStore.loadMovementCandidate(context)?.let { MovementState.fromLabel(it) }
        return next(effectiveState(state, candidate), ranges)
    }

    /**
     * Next delay before a stopped-motion HEARTBEAT: re-publish the shared position's
     * datetime without taking a GPS fix (cheap network-only PUT). Drawn at random within
     * the user-chosen preset range (separate setting from the GPS fix interval, so the
     * shared position can be refreshed much more often than a costly GPS fix).
     */
    fun heartbeatNext(context: android.content.Context): Long {
        val idx = io.github.vipemee.hopmap.auth.SecureStore.loadStoppedHeartbeatIdx(context).coerceIn(PRESETS.indices)
        val r = PRESETS[idx]
        return ThreadLocalRandom.current().nextLong(r.second, r.third + 1)
    }
}
