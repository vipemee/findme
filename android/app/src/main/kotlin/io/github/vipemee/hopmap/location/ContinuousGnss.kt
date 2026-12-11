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

    // F3-2 duty cycle state.
    private val recent = ArrayList<GnssDutyCycle.Sample>()
    private var duty = GnssDutyCycle.Params()
    private var lastMovingAtMs = 0L
    private var suspendedStationary = false

    @Synchronized
    fun isRunning(): Boolean = listener != null

    /**
     * F3-2: called by the vehicle cycle instead of [start]. Opens the request at [baseMs], relaxes it
     * to the steady interval when speed and heading are steady, closes it after a stationary minute
     * (then it stays closed until [noteCycleFix] sees movement), see [GnssDutyCycle].
     */
    @Synchronized
    fun ensure(context: Context, baseMs: Long, minDistanceM: Float, dutyParams: GnssDutyCycle.Params, nowMs: Long = System.currentTimeMillis()) {
        duty = dutyParams
        if (suspendedStationary) return
        if (listener == null) {
            lastMovingAtMs = nowMs // the clock of the stationary rule starts when the request opens
            recent.clear()
            start(context, baseMs, minDistanceM)
            return
        }
        if (GnssDutyCycle.shouldStopStationary(lastMovingAtMs, nowMs, dutyParams)) {
            suspendedStationary = true
            stop(context)
            suspendedStationary = true // stop() clears the flag: set it again after closing
            LogFile.log(TAG, "continuous GNSS closed: no movement for ${dutyParams.stationaryStopMs / 1000} s (re-opens on movement)")
            return
        }
        val target = GnssDutyCycle.targetIntervalMs(recent, baseMs, dutyParams)
        if (params?.first != target) start(context, target, minDistanceM)
    }

    /** F3-2: a fix from the regular cycle; re-opens the request closed by the stationary rule when it shows movement. */
    @Synchronized
    fun noteCycleFix(speedMps: Float?) {
        if (suspendedStationary && GnssDutyCycle.movedAgain(speedMps, duty)) {
            suspendedStationary = false
            LogFile.log(TAG, "movement seen again: continuous GNSS may re-open")
        }
    }

    @Synchronized
    fun start(context: Context, intervalMs: Long, minDistanceM: Float) {
        if (listener != null && params == intervalMs to minDistanceM) return
        stopListener(context)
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
        suspendedStationary = false
        recent.clear()
        val l = listener ?: return
        runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) }
        listener = null
        params = null
        UsageStats.global.continuousGnss(false)
        latest = null
        received.clear()
        LogFile.log(TAG, "continuous GNSS off")
    }

    /** Re-registration with another interval: the buffers and the on-time counter are kept. */
    private fun stopListener(context: Context) {
        val l = listener ?: return
        runCatching { (context.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(l) }
        listener = null
        params = null
    }

    @Synchronized
    private fun onFix(loc: Location) {
        if (!loc.hasAccuracy()) return
        latest = loc
        received += loc
        // F3-2: speed/heading history for the steady rule, and the last time something moved.
        recent += GnssDutyCycle.Sample(if (loc.hasSpeed()) loc.speed else null, if (loc.hasBearing()) loc.bearing else null)
        while (recent.size > 20) recent.removeAt(0)
        if (loc.hasSpeed() && loc.speed >= duty.stationarySpeedMps) lastMovingAtMs = System.currentTimeMillis()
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
