package org.findme.app.location

import java.util.concurrent.ThreadLocalRandom

/**
 * Intervalle d'envoi adaptatif automatique (ADR 10), aucun réglage utilisateur :
 * véhicule 15–30 s, marche 1–2 min, arrêt 5–15 min. Le « véhicule » est détecté à la vitesse
 * (≥ ~11 km/h), la marche/arrêt par l'accéléromètre (MovementDetector).
 */
object AdaptiveInterval {

    const val VEHICLE_MIN_MS = 15_000L
    const val VEHICLE_MAX_MS = 30_000L
    const val WALKING_MIN_MS = 1 * 60_000L
    const val WALKING_MAX_MS = 2 * 60_000L
    const val STOPPED_MIN_MS = 5 * 60_000L
    const val STOPPED_MAX_MS = 15 * 60_000L

    private const val VEHICLE_SPEED_MPS = 3.0f  // ~11 km/h
    private const val WALKING_SPEED_MPS = 0.5f  // ~1,8 km/h : vitesse GPS = on marche

    /** Prochain délai avant envoi, tiré au hasard dans la plage de l'état courant. */
    fun next(moving: Boolean, lastSpeedMps: Float?): Long {
        val r = ThreadLocalRandom.current()
        return when {
            lastSpeedMps != null && lastSpeedMps >= VEHICLE_SPEED_MPS ->
                r.nextLong(VEHICLE_MIN_MS, VEHICLE_MAX_MS + 1)
            // Vitesse GPS fiable même faible (marche) : on ne se fie pas qu'à l'accéléromètre.
            lastSpeedMps != null && lastSpeedMps >= WALKING_SPEED_MPS ->
                r.nextLong(WALKING_MIN_MS, WALKING_MAX_MS + 1)
            moving -> r.nextLong(WALKING_MIN_MS, WALKING_MAX_MS + 1)
            else -> r.nextLong(STOPPED_MIN_MS, STOPPED_MAX_MS + 1)
        }
    }
}
