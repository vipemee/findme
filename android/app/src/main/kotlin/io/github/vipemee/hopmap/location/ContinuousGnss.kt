package io.github.vipemee.hopmap.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import androidx.core.content.ContextCompat
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.util.UsageStats

/**
 * A2-3: continuous GNSS while in a VEHICLE. Switching the GPS on and off every cycle costs a
 * time-to-first-fix each time, often longer than the fix window on phones without assisted GPS
 * (de-googled). In a vehicle one request stays open (interval and minimum distance are user
 * settings); each cycle takes the newest fix, and the fixes received in between are handed out
 * once ([drainBefore]) so the trace of the drive is dense. Stopped as soon as the state leaves
 * VEHICLE or the service stops.
 */
object ContinuousGnss {

    private const val TAG = "ContinuousGnss"

    private var listener: LocationListener? = null
    private var params: Pair<Long, Float>? = null
    private var latest: Location? = null
    private val received = ArrayList<Location>()

    @Synchronized
    fun isRunning(): Boolean = listener != null

    @Synchronized
    fun start(context: Context, intervalMs: Long, minDistanceM: Float) {
        if (listener != null && params == intervalMs to minDistanceM) return
        stop(context)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val l = LocationListener { loc -> onFix(loc) }
        val providers = mutableListOf<String>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
            runCatching { lm.hasProvider(LocationManager.FUSED_PROVIDER) && lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
        ) providers += LocationManager.FUSED_PROVIDER
        if (runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) providers += LocationManager.GPS_PROVIDER
        if (providers.isEmpty()) return
        for (p in providers) {
            try {
                lm.requestLocationUpdates(p, intervalMs, minDistanceM, l, LocationProvider.callbackLooper)
            } catch (e: Exception) {
                LogFile.log(TAG, "requestLocationUpdates($p) failed: ${e.message}")
            }
        }
        listener = l
        params = intervalMs to minDistanceM
        UsageStats.global.continuousGnss(true)
        LogFile.log(TAG, "continuous GNSS on (${intervalMs / 1000} s, ${minDistanceM} m, ${providers.joinToString()})")
    }

    @Synchronized
    fun stop(context: Context) {
        val l = listener ?: return
        runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) }
        listener = null
        params = null
        UsageStats.global.continuousGnss(false)
        latest = null
        received.clear()
        LogFile.log(TAG, "continuous GNSS off")
    }

    @Synchronized
    private fun onFix(loc: Location) {
        if (!loc.hasAccuracy()) return
        latest = loc
        received += loc
        // Bounded: a cycle drains them; if cycles stall, keep only the newest ones.
        while (received.size > 1000) received.removeAt(0)
    }

    /** Newest fix, if newer than [afterMs] and at most [maxAgeMs] old. */
    @Synchronized
    fun latestNewerThan(afterMs: Long, maxAgeMs: Long, nowMs: Long = System.currentTimeMillis()): Location? =
        latest?.takeIf { it.time > afterMs && nowMs - it.time <= maxAgeMs }

    /** The fixes received strictly before [timeMs] (handed out once), oldest first. */
    @Synchronized
    fun drainBefore(timeMs: Long): List<Location> {
        val out = received.filter { it.time < timeMs }
        received.removeAll { it.time <= timeMs }
        return out
    }
}
