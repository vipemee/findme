package org.findme.app.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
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
import org.findme.app.auth.SecureStore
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
 * "Now" position: ALWAYS a fresh fix (never a cached one — a cached fix makes the effective
 * refresh cadence never better than the cache age). The last known fix is reused ONLY as an
 * on-failure fallback (marked reused_last_known in the raw trace), and serves the instant map
 * display via lastKnown().
 *
 * Fix quality (like navigation apps): a single accuracy value never ends the wait early.
 * A fix is "qualified" (accepted immediately) only when it is complete (speed + bearing
 * present) with accuracy below the good-accuracy threshold; otherwise the best fix seen is
 * taken at the end of a max-wait window (a ceiling, not a fixed wait). Coarse fixes received
 * meanwhile are reported through onProvisional (displayed as provisional) and belong in the
 * RAW trace verbatim; only the qualified fix reaches the filtered trace.
 * All thresholds/timeouts are user settings (AGENTS.md rule), read from SecureStore.
 */
object LocationProvider {

    private const val TAG = "LocationProvider"

    /** Location extras marking a reused last-known fix (fallback): original sensor time kept apart. */
    private const val EXTRA_REUSED_LAST_KNOWN = "reused_last_known"
    private const val EXTRA_SENSOR_TIME_MS = "sensor_time_ms"

    /**
     * Dedicated background looper for the location callbacks: NEVER the main looper.
     * The onProvisional handlers do disk I/O (encrypted trace writes, log file) and must
     * not freeze the UI thread (ANR "FindMe ne répond pas"). UI callers hop to the main
     * thread themselves when they need to touch views.
     */
    private val callbackThread = HandlerThread("LocationCallbacks").also { it.start() }
    private val callbackLooper: Looper = callbackThread.looper

    /**
     * A fix is "qualified" (ends the wait immediately) when it is complete — speed AND
     * bearing present, i.e. not a coarse network fix with only timestamp+accuracy — and its
     * accuracy is below the good-accuracy threshold. (A bare accuracy of 50 m let coarse
     * network fixes pass as final: wrong points published as "sharp 50 m".)
     */
    private fun isQualified(loc: Location, goodAccuracyM: Float): Boolean =
        loc.hasSpeed() && loc.hasBearing() && loc.hasAccuracy() && loc.accuracy < goodAccuracyM

    /**
     * Keeps the most accurate fix seen; returns true when the wait can stop: either the fix
     * is qualified, or the max-wait ceiling elapsed since the first fix received.
     */
    private fun keepBest(
        box: Array<Location?>,
        loc: Location,
        goodAccuracyM: Float,
        maxWaitMs: Long,
        firstFixAtMs: Long,
    ): Boolean {
        val cur = box[0]
        if (cur == null || !loc.hasAccuracy() || !cur.hasAccuracy() || loc.accuracy <= cur.accuracy) {
            box[0] = loc
        }
        if (isQualified(loc, goodAccuracyM)) return true
        return firstFixAtMs > 0 && System.currentTimeMillis() - firstFixAtMs >= maxWaitMs
    }

    /** Marks a last-known fix reused as a fallback: reuse time becomes the point time, the original sensor time is kept in extras. */
    private fun markReused(loc: Location): Location {
        val extras = loc.extras ?: Bundle().also { loc.extras = it }
        extras.putBoolean(EXTRA_REUSED_LAST_KNOWN, true)
        extras.putLong(EXTRA_SENSOR_TIME_MS, loc.time)
        loc.time = System.currentTimeMillis()
        return loc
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
    private fun fusedFreshLocation(
        context: Context,
        timeoutS: Long,
        maxWaitMs: Long,
        goodAccuracyM: Float,
        intervalMs: Long,
        minIntervalMs: Long,
        onProvisional: ((Location) -> Unit)?,
    ): Location? {
        val client = LocationServices.getFusedLocationProviderClient(context)
        val box = arrayOfNulls<Location>(1)
        val firstFixAt = longArrayOf(0L)
        val latch = CountDownLatch(1)
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation ?: return
                if (firstFixAt[0] == 0L) firstFixAt[0] = System.currentTimeMillis()
                // Don't stop at the first (often coarse network) fix: report it as provisional,
                // keep the best one, and finish early only on a qualified fix or at the max-wait ceiling.
                if (!isQualified(loc, goodAccuracyM)) {
                    onProvisional?.let {
                        try {
                            it(loc)
                        } catch (e: Exception) {
                            LogFile.log(TAG, "provisional callback error: ${e.message}")
                        }
                    }
                }
                if (keepBest(box, loc, goodAccuracyM, maxWaitMs, firstFixAt[0])) latch.countDown()
            }
        }
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, intervalMs)
            .setMinUpdateIntervalMillis(minIntervalMs)
            .setWaitForAccurateLocation(true)
            .build()
        client.requestLocationUpdates(request, callback, callbackLooper)
        try {
            latch.await(timeoutS, TimeUnit.SECONDS)
        } finally {
            client.removeLocationUpdates(callback)
        }
        return box[0]
    }

    /**
     * Always requests a FRESH fix (the last-known cache is never served here — see class doc).
     * onProvisional is called for each non-qualified (coarse) fix received while waiting, so the
     * caller can display it immediately marked as provisional and update it in place when a
     * refined fix arrives. Throws only when no fix at all is available (not even last known).
     */
    @Throws(Exception::class)
    fun getFreshLocation(
        context: Context,
        onProvisional: ((Location) -> Unit)? = null,
    ): Location {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            throw SecurityException("Location permission missing")
        }
        val timeoutS = SecureStore.loadLocationTimeoutS(context)
        val maxWaitMs = SecureStore.loadLocationMaxWaitMs(context)
        val goodAccuracyM = SecureStore.loadGoodAccuracyM(context)

        // 1) Fused provider (stock via GMS, /e/OS via microG): all sources.
        if (fusedAvailable(context)) {
            try {
                val client = LocationServices.getFusedLocationProviderClient(context)
                val t0 = System.currentTimeMillis()
                fusedFreshLocation(
                    context, timeoutS, maxWaitMs, goodAccuracyM,
                    SecureStore.loadFusedIntervalMs(context), SecureStore.loadFusedMinIntervalMs(context),
                    onProvisional,
                )?.let {
                    LogFile.log(TAG, "position: fresh fused fix in ${System.currentTimeMillis() - t0} ms, provider=${it.provider}, accuracy=${if (it.hasAccuracy()) it.accuracy else -1f} m")
                    return it
                }
                // On failure only: fall back to the last known fix, marked as reused.
                fusedLastKnown(client, minOf(timeoutS, 3L))?.let {
                    LogFile.log(TAG, "position: fallback to fused last known (age ${(System.currentTimeMillis() - it.time) / 1000} s, marked reused)")
                    return markReused(it)
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "fused provider failed, falling back to raw LocationManager: ${e.message}")
            }
        }

        // 2) Fallback: raw LocationManager (network + GPS).
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager

        val t0 = System.currentTimeMillis()
        val box = arrayOfNulls<Location>(1)
        val firstFixAt = longArrayOf(0L)
        val latch = CountDownLatch(1)
        val listener = LocationListener { loc ->
            if (firstFixAt[0] == 0L) firstFixAt[0] = System.currentTimeMillis()
            if (!isQualified(loc, goodAccuracyM)) {
                onProvisional?.let {
                    try {
                        it(loc)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "provisional callback error: ${e.message}")
                    }
                }
            }
            if (keepBest(box, loc, goodAccuracyM, maxWaitMs, firstFixAt[0])) latch.countDown()
        }
        val providers = mutableListOf<String>()
        if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) providers.add(LocationManager.NETWORK_PROVIDER)
        if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) providers.add(LocationManager.GPS_PROVIDER)
        if (providers.isEmpty()) {
            throw Exception("No active location provider (location off?)")
        }
        for (p in providers) {
            try {
                lm.requestSingleUpdate(p, listener, callbackLooper)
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
        bestLastKnown(lm)?.let {
            LogFile.log(TAG, "position: fallback to last known (age ${(System.currentTimeMillis() - it.time) / 1000} s, marked reused)")
            return markReused(it)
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
        // Reused last-known fallback: the point time is the reuse time; the original
        // sensor timestamp is kept in a separate field so the RAW entry stays traceable.
        val extras = loc.extras
        if (extras != null && extras.getBoolean(EXTRA_REUSED_LAST_KNOWN, false)) {
            props.put("reused_last_known", true)
            props.put("sensor_timestamp", geojsonTimestamp(extras.getLong(EXTRA_SENSOR_TIME_MS, loc.time)))
        }
        feature.put("properties", props)
        return feature.toString(2)
    }

    /**
     * Stamps a GeoJSON point with the sampling metadata for the export/history:
     * "sampling_interval_ms" = the adaptive interval that governed this acquisition,
     * "provisional" = true for coarse fixes received while waiting for a refined one, and
     * "movement" = the movement state (stopped/walking/vehicle) at acquisition time, so a
     * clicked point can show a motion-type icon.
     */
    fun stampGeoJson(geojson: String, intervalMs: Long?, provisional: Boolean = false, movement: String? = null, steps: Long? = null): String {
        return try {
            val o = JSONObject(geojson)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            if (intervalMs != null && intervalMs > 0) p.put("sampling_interval_ms", intervalMs)
            if (provisional) p.put("provisional", true)
            if (movement != null) p.put("movement", movement)
            if (steps != null) p.put("steps", steps)
            o.toString()
        } catch (e: Exception) {
            geojson
        }
    }

    fun geojsonTimestamp(timeMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(timeMs))
    }
}
