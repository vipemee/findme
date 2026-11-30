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
 * Hybrid location, to work everywhere:
 * 1. Fused provider (FusedLocationProviderClient) when Google Play Services are
 *    available — stock Android natively, /e/OS via microG (UnifiedNlp, fuses
 *    GPS + Wi-Fi/cellular depending on the configured backend), also reusing fixes
 *    already obtained by other apps.
 * 2. Fallback to the raw LocationManager (network + GPS, never the "passive" provider) when
 *    the fused provider is absent (/e/OS without microG, etc.) — adapted from ShareMyLoc.
 * "Now" position: last known reused if < 2 min old, otherwise a fresh fix
 * (15 s max), fallback to the last known one otherwise.
 */
object LocationProvider {

    private const val TAG = "LocationProvider"
    private const val LAST_KNOWN_MAX_AGE_MS = 2 * 60 * 1000L
    private const val LOCATION_TIMEOUT_S = 15L

    /** A fix at least this accurate (68% radius, meters) finishes the wait early. */
    private const val GOOD_ACCURACY_M = 50f

    /** Keeps the most accurate fix seen; returns true when the fix is good enough to stop waiting. */
    private fun keepBest(box: Array<Location?>, loc: Location): Boolean {
        val cur = box[0]
        if (cur == null || !loc.hasAccuracy() || !cur.hasAccuracy() || loc.accuracy <= cur.accuracy) {
            box[0] = loc
        }
        return loc.hasAccuracy() && loc.accuracy <= GOOD_ACCURACY_M
    }

    /** True if the fused provider is available: GMS on stock Android, microG on /e/OS. */
    private fun fusedAvailable(context: Context): Boolean {
        return try {
            GoogleApiAvailability.getInstance()
                .isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS
        } catch (e: Throwable) {
            false
        }
    }

    /** Last known location from the fused provider (aggregates GPS + Wi-Fi/cellular from other apps). */
    private fun fusedLastKnown(client: FusedLocationProviderClient, timeoutS: Long): Location? {
        return try {
            Tasks.await(client.lastLocation, timeoutS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            LogFile.log(TAG, "fused lastLocation unavailable: ${e.message}")
            null
        }
    }

    /** Fresh fix via the fused provider (GPS + network + Wi-Fi + BLE depending on the backend). */
    private fun fusedFreshLocation(context: Context, timeoutS: Long): Location? {
        val client = LocationServices.getFusedLocationProviderClient(context)
        val box = arrayOfNulls<Location>(1)
        val latch = CountDownLatch(1)
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                // Don't stop at the first (often coarse network) fix: keep the best one
                // and finish early only once accuracy is good.
                if (keepBest(box, loc)) latch.countDown()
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
            throw SecurityException("Location permission missing")
        }

        // 1) Fused provider (stock via GMS, /e/OS via microG): all sources.
        if (fusedAvailable(context)) {
            try {
                val client = LocationServices.getFusedLocationProviderClient(context)
                if (maxLastKnownAgeMs > 0) {
                    val last = fusedLastKnown(client, minOf(timeoutS, 3L))
                    if (last != null && System.currentTimeMillis() - last.time < maxLastKnownAgeMs) {
                        LogFile.log(TAG, "position: reused fused last known (age ${(System.currentTimeMillis() - last.time) / 1000} s)")
                        return last
                    }
                }
                val t0 = System.currentTimeMillis()
                fusedFreshLocation(context, timeoutS)?.let {
                    LogFile.log(TAG, "position: fresh fused fix in ${System.currentTimeMillis() - t0} ms, provider=${it.provider}, accuracy=${if (it.hasAccuracy()) it.accuracy else -1f} m")
                    return it
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "fused provider failed, falling back to raw LocationManager: ${e.message}")
            }
        }

        // 2) Fallback: raw LocationManager (network + GPS).
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        val best = bestLastKnown(lm)
        if (best != null && System.currentTimeMillis() - best.time < maxLastKnownAgeMs) {
            LogFile.log(TAG, "position: reused last known (age ${(System.currentTimeMillis() - best.time) / 1000} s)")
            return best
        }

        val t0 = System.currentTimeMillis()
        val box = arrayOfNulls<Location>(1)
        val latch = CountDownLatch(1)
        val listener = LocationListener { loc ->
            // Same rule as the fused path: keep the most accurate fix, stop early only if good.
            if (keepBest(box, loc)) latch.countDown()
        }
        val providers = mutableListOf<String>()
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) providers.add(LocationManager.NETWORK_PROVIDER)
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) providers.add(LocationManager.GPS_PROVIDER)
        if (providers.isEmpty()) {
            throw Exception("No active location provider (location off?)")
        }
        for (p in providers) {
            try {
                lm.requestSingleUpdate(p, listener, Looper.getMainLooper())
            } catch (e: Exception) {
                LogFile.log(TAG, "requestSingleUpdate($p) failed: ${e.message}")
            }
        }
        latch.await(timeoutS, TimeUnit.SECONDS)
        lm.removeUpdates(listener)
        box[0]?.let {
            LogFile.log(TAG, "position: fresh fix in ${System.currentTimeMillis() - t0} ms, provider=${it.provider}, accuracy=${if (it.hasAccuracy()) it.accuracy else -1f} m")
            return it
        }
        if (best != null) {
            LogFile.log(TAG, "position: fallback to last known (age ${(System.currentTimeMillis() - best.time) / 1000} s)")
            return best
        }
        throw Exception("No position available (location off?)")
    }

    /** Last known position (no network/GPS wait) — immediate display on the map. */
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
                // fallback to the raw LocationManager below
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
                // provider unavailable
            }
        }
        return best
    }

    /**
     * Serializes the position as GeoJSON (RFC 7946): geometry = Point [lon, lat, alt?],
     * properties = ISO-8601 UTC timestamp, accuracy_m (68% confidence radius), altitude_m,
     * speed_mps, bearing_deg, provider. This plaintext is then encrypted with MLS.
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
