package org.findme.app.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import org.findme.app.util.LogFile
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Localisation sans Google (pas de Play Services, jamais le provider « passive") — repris de
 * ShareMyLoc. Position « maintenant » : dernière position réutilisée si < 2 min, sinon
 * requestSingleUpdate réseau + GPS (15 s max), repli sur la dernière connue sinon.
 */
object LocationProvider {

    private const val TAG = "LocationProvider"
    private const val LAST_KNOWN_MAX_AGE_MS = 2 * 60 * 1000L
    private const val LOCATION_TIMEOUT_S = 15L

    @Throws(Exception::class)
    fun getFreshLocation(context: Context): Location {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Permission localisation manquante")
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        val best = bestLastKnown(lm)
        if (best != null && System.currentTimeMillis() - best.time < LAST_KNOWN_MAX_AGE_MS) {
            LogFile.log(TAG, "position: dernière connue réutilisée (âge ${(System.currentTimeMillis() - best.time) / 1000} s)")
            return best
        }

        val t0 = System.currentTimeMillis()
        val box = arrayOfNulls<Location>(1)
        val latch = CountDownLatch(1)
        val listener = LocationListener { loc ->
            if (box[0] == null || loc.time > box[0]!!.time) {
                box[0] = loc
            }
            latch.countDown()
        }
        val providers = mutableListOf<String>()
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) providers.add(LocationManager.NETWORK_PROVIDER)
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) providers.add(LocationManager.GPS_PROVIDER)
        if (providers.isEmpty()) {
            throw Exception("Aucun provider de localisation actif (localisation éteinte ?)")
        }
        for (p in providers) {
            try {
                lm.requestSingleUpdate(p, listener, Looper.getMainLooper())
            } catch (e: Exception) {
                LogFile.log(TAG, "requestSingleUpdate($p) a échoué: ${e.message}")
            }
        }
        latch.await(LOCATION_TIMEOUT_S, TimeUnit.SECONDS)
        lm.removeUpdates(listener)
        box[0]?.let {
            LogFile.log(TAG, "position: fix frais en ${System.currentTimeMillis() - t0} ms, provider=${it.provider}")
            return it
        }
        if (best != null) {
            LogFile.log(TAG, "position: repli sur dernière connue (âge ${(System.currentTimeMillis() - best.time) / 1000} s)")
            return best
        }
        throw Exception("Aucune position disponible (localisation éteinte ?)")
    }

    private fun bestLastKnown(lm: LocationManager): Location? {
        var best: Location? = null
        for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)) {
            try {
                val l = lm.getLastKnownLocation(p) ?: continue
                if (best == null || l.time > best.time) best = l
            } catch (e: Exception) {
                // provider indisponible
            }
        }
        return best
    }

    /**
     * Sérialise la position en GeoJSON (RFC 7946) : geometry = Point [lon, lat, alt?],
     * properties = timestamp ISO-8601 UTC, accuracy_m (rayon de confiance 68 %), altitude_m,
     * speed_mps, bearing_deg, provider. C'est ce clair qui est ensuite chiffré MLS.
     */
    fun buildGeoJson(loc: Location): String {
        val feature = JSONObject()
        feature.put("type", "Feature")
        val coords = JSONArray()
        coords.put(loc.longitude)
        coords.put(loc.latitude)
        if (loc.hasAltitude()) {
            coords.put(loc.altitude)
        }
        val geom = JSONObject()
        geom.put("type", "Point")
        geom.put("coordinates", coords)
        feature.put("geometry", geom)
        val props = JSONObject()
        props.put("timestamp", geojsonTimestamp(loc.time))
        props.put("accuracy_m", if (loc.hasAccuracy()) loc.accuracy else JSONObject.NULL)
        if (loc.hasAltitude()) props.put("altitude_m", loc.altitude)
        if (loc.hasSpeed()) props.put("speed_mps", loc.speed)
        if (loc.hasBearing()) props.put("bearing_deg", loc.bearing)
        props.put("provider", loc.provider)
        feature.put("properties", props)
        return feature.toString(2)
    }

    fun geojsonTimestamp(timeMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(timeMs))
    }
}
