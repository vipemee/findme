package io.github.vipemee.hopmap.location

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
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.util.UsageStats
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Location WITHOUT any Google library (F-Droid, /e/OS, de-googled phones): only the platform
 * android.location.LocationManager — the AOSP FUSED_PROVIDER when present (API 31+), plus GPS
 * and NETWORK (on /e/OS, network = microG's location backends), all requested together, best
 * fix wins. Last-known lookups also read the free PASSIVE provider (fixes of other apps).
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
     * not freeze the UI thread (ANR "HopMap ne répond pas"). UI callers hop to the main
     * thread themselves when they need to touch views.
     */
    private val callbackThread = HandlerThread("LocationCallbacks").also { it.start() }
    internal val callbackLooper: Looper = callbackThread.looper

    /**
     * A fix is "qualified" (ends the wait immediately) when it is complete — speed AND
     * bearing present, i.e. not a coarse network fix with only timestamp+accuracy — and its
     * accuracy is below the good-accuracy threshold. (A bare accuracy of 50 m let coarse
     * network fixes pass as final: wrong points published as "sharp 50 m".)
     */
    private fun isQualified(loc: Location, goodAccuracyM: Float, requireSpeed: Boolean): Boolean =
        loc.hasAccuracy() && loc.accuracy < goodAccuracyM && (!requireSpeed || loc.hasSpeed())

    /**
     * Keeps the most accurate fix seen; returns true when the wait can stop: either the fix
     * is qualified, or the max-wait ceiling elapsed since the first fix received.
     */
    private fun keepBest(
        box: Array<Location?>,
        loc: Location,
        goodAccuracyM: Float,
        requireSpeed: Boolean,
        maxWaitMs: Long,
        firstFixAtMs: Long,
    ): Boolean {
        val cur = box[0]
        if (cur == null || !loc.hasAccuracy() || !cur.hasAccuracy() || loc.accuracy <= cur.accuracy) {
            box[0] = loc
        }
        if (isQualified(loc, goodAccuracyM, requireSpeed)) return true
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

    /**
     * Platform providers to listen to, best first. NO Google Play Services (F-Droid, /e/OS,
     * de-googled phones): only android.location.LocationManager.
     * - FUSED_PROVIDER (API 31+) when the platform has one: AOSP fused provider (GPS + network);
     *   on a phone with Google services it is served by the system, without linking any GMS lib.
     * - GPS and NETWORK (on /e/OS, NETWORK = microG + BeaconDB/Mozilla-style backends).
     * All enabled ones are requested together; the best fix wins (keepBest).
     */
    private fun activeProviders(lm: LocationManager): List<String> {
        val out = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            try {
                if (lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                    out.add(LocationManager.FUSED_PROVIDER)
                }
            } catch (_: Exception) {
            }
        }
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (lm.isProviderEnabled(p)) out.add(p)
            } catch (_: Exception) {
            }
        }
        return out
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
        // A2-1: a speed is required to qualify only when the device is moving — a stationary
        // phone has no meaningful speed/bearing and used to keep the GPS on for the full window.
        val requireSpeed = MovementState.fromLabel(SecureStore.loadMovementClass(context)) != MovementState.STOPPED

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        // A2-3: in a vehicle the GNSS request stays open — take its newest fix, no new request.
        ContinuousGnss.latestNewerThan(SecureStore.loadLastFixSensorMs(context), SecureStore.loadPassiveMaxAgeMs(context))?.let {
            LogFile.log(TAG, "position: continuous GNSS fix (age ${(System.currentTimeMillis() - it.time) / 1000} s, accuracy=${it.accuracy} m)")
            SecureStore.saveLastFixSensorMs(context, it.time)
            UsageStats.global.locationCycle("continuous")
            return it
        }
        // A2-4: a fix another app (navigation, sports…) obtained moments ago is free: reuse it
        // instead of powering the GPS. Only if it is recent, accurate, NEWER than the last fix
        // we used (never our own previous fix again), and carries a speed when one is needed.
        borrowableFix(
            candidates = lastKnownAll(lm),
            nowMs = System.currentTimeMillis(),
            maxAgeMs = SecureStore.loadPassiveMaxAgeMs(context),
            maxAccuracyM = SecureStore.loadPassiveMaxAccuracyM(context),
            requireSpeed = requireSpeed,
            lastUsedSensorMs = SecureStore.loadLastFixSensorMs(context),
        )?.let {
            LogFile.log(TAG, "position: borrowed a fix from another app (provider=${it.provider}, age ${(System.currentTimeMillis() - it.time) / 1000} s, accuracy=${it.accuracy} m), GPS not started")
            SecureStore.saveLastFixSensorMs(context, it.time)
            UsageStats.global.locationCycle("borrowed")
            return it
        }
        val t0 = System.currentTimeMillis()
        val box = arrayOfNulls<Location>(1)
        val firstFixAt = longArrayOf(0L)
        val latch = CountDownLatch(1)
        val listener = LocationListener { loc ->
            if (firstFixAt[0] == 0L) firstFixAt[0] = System.currentTimeMillis()
            // Don't stop at the first (often coarse network) fix: report it as provisional,
            // keep the best one, and finish early only on a qualified fix or at the max-wait ceiling.
            if (!isQualified(loc, goodAccuracyM, requireSpeed)) {
                onProvisional?.let {
                    try {
                        it(loc)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "provisional callback error: ${e.message}")
                    }
                }
            }
            if (keepBest(box, loc, goodAccuracyM, requireSpeed, maxWaitMs, firstFixAt[0])) latch.countDown()
        }
        val providers = activeProviders(lm)
        if (providers.isEmpty()) {
            throw Exception("No active location provider (location off?)")
        }
        // Continuous updates for the duration of the window (requestSingleUpdate is deprecated
        // and gave only ONE fix per provider, so a coarse first fix could never be refined).
        val intervalMs = SecureStore.loadFusedIntervalMs(context)
        for (p in providers) {
            try {
                lm.requestLocationUpdates(p, intervalMs, 0f, listener, callbackLooper)
            } catch (e: Exception) {
                LogFile.log(TAG, "requestLocationUpdates($p) failed: ${e.message}")
            }
        }
        try {
            latch.await(timeoutS, TimeUnit.SECONDS)
        } finally {
            lm.removeUpdates(listener)
            UsageStats.global.gnssWindow(System.currentTimeMillis() - t0)
            UsageStats.global.locationCycle("fresh")
        }
        box[0]?.let {
            LogFile.log(TAG, "position: fresh fix in ${System.currentTimeMillis() - t0} ms, provider=${it.provider}, accuracy=${if (it.hasAccuracy()) it.accuracy else -1f} m (providers=${providers.joinToString()})")
            SecureStore.saveLastFixSensorMs(context, it.time)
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
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return bestLastKnown(lm)
    }

    /** Newest last-known fix of any platform provider; PASSIVE includes fixes other apps obtained (free). */
    private fun bestLastKnown(lm: LocationManager): Location? = lastKnownAll(lm).maxByOrNull { it.time }

    /** Last-known fix of every platform provider (PASSIVE = whatever fix any app got last). */
    private fun lastKnownAll(lm: LocationManager): List<Location> {
        val providers = mutableListOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) providers.add(LocationManager.FUSED_PROVIDER)
        return providers.mapNotNull { p -> try { lm.getLastKnownLocation(p) } catch (e: Exception) { null } }
    }


    private fun borrowableFix(
        candidates: List<Location>,
        nowMs: Long,
        maxAgeMs: Long,
        maxAccuracyM: Float,
        requireSpeed: Boolean,
        lastUsedSensorMs: Long,
    ): Location? {
        if (maxAgeMs <= 0) return null
        return FixReuse.pickBorrowable(
            candidates.map { FixReuse.Fix(it, it.time, if (it.hasAccuracy()) it.accuracy else null, it.hasSpeed()) },
            nowMs, maxAgeMs, maxAccuracyM, requireSpeed, lastUsedSensorMs,
        )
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
    fun stampGeoJson(geojson: String, intervalMs: Long?, provisional: Boolean = false, movement: String? = null, steps: Long? = null, gapMovement: String? = null, gapReason: String? = null): String {
        return try {
            val o = JSONObject(geojson)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            if (gapReason != null) p.put("gap_reason", gapReason)
            if (intervalMs != null && intervalMs > 0) p.put("sampling_interval_ms", intervalMs)
            if (provisional) p.put("provisional", true)
            if (movement != null) p.put("movement", movement)
            if (steps != null) p.put("steps", steps)
            if (gapMovement != null) p.put("gap_movement", gapMovement)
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
