package io.github.vipemee.hopmap.location

/**
 * Filtre de plausibilité des positions publiées (anti-spikes) :
 * - rejette les fixes dont la précision déclarée dépasse maxAccuracyM (ex. fix réseau à 8–10 km) ;
 * - rejette les « téléportations » : vitesse implicite entre deux points > maxSpeedMps alors que
 *   la distance dépasse la somme des rayons de précision (artefact du provider fusionné, vu sur
 *   certains appareils où l'accuracy reste bloquée à ±50 m).
 */
object PositionFilter {

    data class Pt(val lat: Double, val lon: Double, val timeMs: Long, val accM: Float)

    /**
     * Thresholds are user settings passed by the caller (AGENTS.md rule: never hardcoded
     * constants): maxAccuracyM rejects network-grade artefacts, maxSpeedMps (~144 km/h at
     * 40 m/s) rejects teleport artefacts beyond the combined accuracy circles.
     */
    fun accept(prev: Pt?, cur: Pt, maxAccuracyM: Float, maxSpeedMps: Float): Boolean {
        if (cur.accM > maxAccuracyM) return false
        if (prev != null && cur.timeMs > prev.timeMs) {
            val dt = (cur.timeMs - prev.timeMs) / 1000.0
            val d = distanceM(prev.lat, prev.lon, cur.lat, cur.lon)
            if (d / dt > maxSpeedMps && d > prev.accM + cur.accM) return false
        }
        return true
    }

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val h = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.asin(Math.sqrt(h))
    }
}
