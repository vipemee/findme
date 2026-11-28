package org.findme.app.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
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
 * Localisation hybride, pour fonctionner partout :
 * 1. Provider fusionné (FusedLocationProviderClient) quand les Google Play Services sont
 *    disponibles — Android stock nativement, /e/OS via microG (UnifiedNlp, fusion
 *    GPS + Wi-Fi/cellule selon le backend configuré), en réutilisant aussi les fixes
 *    déjà obtenus par d'autres apps.
 * 2. Repli sur le LocationManager brut (réseau + GPS, jamais le provider « passive ») quand
 *    le provider fusionné est absent (/e/OS sans microG, etc.) — repris de ShareMyLoc.
 * Position « maintenant » : dernière position réutilisée si < 2 min, sinon fix frais
 * (15 s max), repli sur la dernière connue sinon.
 */
object LocationProvider {

    private const val TAG = "LocationProvider"
    private const val LAST_KNOWN_MAX_AGE_MS = 2 * 60 * 1000L
    private const val LOCATION_TIMEOUT_S = 15L

    /** Vrai si le provider fusionné est dispo : GMS sur Android stock, microG sur /e/OS. */
    private fun fusedAvailable(context: Context): Boolean {
        return try {
            GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        } catch (e: Throwable) {
            false
        }
    }

    /** Dernière position du provider fusionné (agrège GPS + Wi-Fi/cellule des autres apps). */
    private fun fusedLastKnown(client: FusedLocationProviderClient, timeoutS: Long): Location? {
        return try {
            Tasks.await(client.lastLocation, timeoutS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            LogFile.log(TAG, "fused lastLocation indisponible: ${e.message}")
            null
        }
    }

    /** Fix frais via le provider fusionné (GPS + réseau + Wi-Fi + BLE selon le backend). */
    private fun fusedFreshLocation(context: Context, timeoutS: Long): Location? {
        val client = LocationServices.getFusedLocationProviderClient(context)
        val box = arrayOfNulls<Location>(1)
        val latch = CountDownLatch(1)
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                if (box[0] == null || loc.time > box[0]!!.time) box[0] = loc
                latch.countDown()
            }
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L)
            .setMinUpdateIntervalMillis(2_000L)
            .setWaitForAccurateLocation(true)
            .build()
        client.requestLocationUpdates(request, callback, Looper.getMainLooper())
        try {
            latch.await(timeoutS, TimeUnit.SECONDS)
        } finally {
            client.removeLocationUpdates(callback)
        }
        return box[0]
    }

    @Throws(Exception::class)
    fun getFreshLocation(
        context: Context,
        maxLastKnownAgeMs: Long = LAST_KNOWN_MAX_AGE_MS,
        timeoutS: Long = LOCATION_TIMEOUT_S,
    ): Location {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Permission localisation manquante")
        }

        // 1) Provider fusionné (stock via GMS, /e/OS via microG) : toutes les sources.
        if (fusedAvailable(context)) {
            try {
                val client = LocationServices.getFusedLocationProviderClient(context)
                if (maxLastKnownAgeMs > 0) {
                    val last = fusedLastKnown(client, minOf(timeoutS, 3L))
                    if (last != null && System.currentTimeMillis() - last.time < maxLastKnownAgeMs) {
                        LogFile.log(TAG, "position: dernière connue fusionnée réutilisée (âge ${(System.currentTimeMillis() - last.time) / 1000} s)")
                        return last
                    }
                }
                val t0 = System.currentTimeMillis()
                fusedFreshLocation(context, timeoutS)?.let {
                    LogFile.log(TAG, "position: fix frais fusionné en ${System.currentTimeMillis() - t0} ms, provider=${it.provider}")
                    return it
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "provider fusionné en échec, repli sur LocationManager brut: ${e.message}")
            }
        }

        // 2) Repli : LocationManager brut (réseau + GPS).
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        val best = bestLastKnown(lm)
        if (best != null && System.currentTimeMillis() - best.time < maxLastKnownAgeMs) {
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
        latch.await(timeoutS, TimeUnit.SECONDS)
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

    /** Dernière position connue (sans attente réseau/GPS) — affichage immédiat sur la carte. */
    fun lastKnown(context: Context): Location? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        if (fusedAvailable(context)) {
            try {
                fusedLastKnown(LocationServices.getFusedLocationProviderClient(context), 3L)?.let { return it }
            } catch (e: Exception) {
                // repli sur LocationManager brut ci-dessous
            }
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return bestLastKnown(lm)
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
