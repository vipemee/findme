package org.findme.app.location

/**
 * Filtre de plausibilité des positions publiées (anti-spikes) :
 * - rejette les fixes dont la précision déclarée dépasse MAX_ACCURACY_M (ex. fix réseau à 8–10 km) ;
 * - rejette les « téléportations » : vitesse implicite entre deux points > MAX_SPEED_MPS alors que
 *   la distance dépasse la somme des rayons de précision (artefact du provider fusionné, vu sur
 *   certains appareils où l'accuracy reste bloquée à ±50 m).
 */
object PositionFilter {

    const val MAX_ACCURACY_M = 100f
    const val MAX_SPEED_MPS = 40f // ~144 km/h : au-delà, c'est un artefact

    data class Pt(val lat: Double, val lon: Double, val timeMs: Long, val accM: Float)

    fun accept(prev: Pt?, cur: Pt): Boolean {
        if (cur.accM > MAX_ACCURACY_M) return false
        if (prev != null && cur.timeMs > prev.timeMs) {
            val dt = (cur.timeMs - prev.timeMs) / 1000.0
            val d = distanceM(prev.lat, prev.lon, cur.lat, cur.lon)
            if (d / dt > MAX_SPEED_MPS && d > prev.accM + cur.accM) return false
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
