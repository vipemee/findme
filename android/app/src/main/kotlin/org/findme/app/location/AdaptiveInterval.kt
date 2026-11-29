package org.findme.app.location

import java.util.concurrent.ThreadLocalRandom

/**
 * Automatic adaptive send interval (ADR 10), no user setting:
 * vehicle 15–30 s, walking 1–2 min, stopped 5–15 min. "Vehicle" is detected by speed
 * (≥ ~11 km/h), walking/stopped via the accelerometer (MovementDetector).
 */
object AdaptiveInterval {

    const val VEHICLE_MIN_MS = 15_000L
    const val VEHICLE_MAX_MS = 30_000L
    const val WALKING_MIN_MS = 1 * 60_000L
    const val WALKING_MAX_MS = 2 * 60_000L
    const val STOPPED_MIN_MS = 5 * 60_000L
    const val STOPPED_MAX_MS = 15 * 60_000L

    private const val VEHICLE_SPEED_MPS = 3.0f  // ~11 km/h
    private const val WALKING_SPEED_MPS = 0.5f  // ~1.8 km/h: GPS speed = walking

    /** Selectable frequency presets (label resource + min/max delay). */
    val PRESETS: List<Triple<Int, Long, Long>> = listOf(
        Triple(org.findme.app.R.string.interval_preset_15_30s, 15_000L, 30_000L),
        Triple(org.findme.app.R.string.interval_preset_30_60s, 30_000L, 60_000L),
        Triple(org.findme.app.R.string.interval_preset_1_2min, 60_000L, 120_000L),
        Triple(org.findme.app.R.string.interval_preset_2_5min, 120_000L, 300_000L),
        Triple(org.findme.app.R.string.interval_preset_5_15min, 300_000L, 900_000L),
        Triple(org.findme.app.R.string.interval_preset_15_30min, 900_000L, 1_800_000L),
    )

    /** Per-condition ranges, chosen by the user in Settings (indices into [PRESETS]). */
    data class Ranges(val vehicleIdx: Int, val walkingIdx: Int, val stoppedIdx: Int) {
        fun vehicle() = PRESETS[vehicleIdx.coerceIn(PRESETS.indices)]
        fun walking() = PRESETS[walkingIdx.coerceIn(PRESETS.indices)]
        fun stopped() = PRESETS[stoppedIdx.coerceIn(PRESETS.indices)]
    }

    val DEFAULT_RANGES = Ranges(vehicleIdx = 0, walkingIdx = 2, stoppedIdx = 4)

    /** Next delay before sending, drawn at random within the current state's range. */
    fun next(moving: Boolean, lastSpeedMps: Float?, ranges: Ranges = DEFAULT_RANGES): Long {
        val r = ThreadLocalRandom.current()
        return when {
            lastSpeedMps != null && lastSpeedMps >= VEHICLE_SPEED_MPS ->
                r.nextLong(ranges.vehicle().second, ranges.vehicle().third + 1)
            // Reliable GPS speed even when low (walking): we don't rely on the accelerometer alone.
            lastSpeedMps != null && lastSpeedMps >= WALKING_SPEED_MPS ->
                r.nextLong(ranges.walking().second, ranges.walking().third + 1)
            moving -> r.nextLong(ranges.walking().second, ranges.walking().third + 1)
            else -> r.nextLong(ranges.stopped().second, ranges.stopped().third + 1)
        }
    }
}
