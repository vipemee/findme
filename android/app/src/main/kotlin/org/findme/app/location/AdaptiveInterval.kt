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

    /** Next delay before sending, drawn at random within the current state's range. */
    fun next(moving: Boolean, lastSpeedMps: Float?): Long {
        val r = ThreadLocalRandom.current()
        return when {
            lastSpeedMps != null && lastSpeedMps >= VEHICLE_SPEED_MPS ->
                r.nextLong(VEHICLE_MIN_MS, VEHICLE_MAX_MS + 1)
            // Reliable GPS speed even when low (walking): we don't rely on the accelerometer alone.
            lastSpeedMps != null && lastSpeedMps >= WALKING_SPEED_MPS ->
                r.nextLong(WALKING_MIN_MS, WALKING_MAX_MS + 1)
            moving -> r.nextLong(WALKING_MIN_MS, WALKING_MAX_MS + 1)
            else -> r.nextLong(STOPPED_MIN_MS, STOPPED_MAX_MS + 1)
        }
    }
}
