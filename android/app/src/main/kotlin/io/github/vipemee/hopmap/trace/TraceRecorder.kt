package io.github.vipemee.hopmap.trace

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.location.PositionGate
import io.github.vipemee.hopmap.util.UsageStats

/**
 * F4-3: runtime wrapper of [TraceThinning]. Loads the thresholds from the settings and the held-back
 * tail from the persisted prefs (the foreground service and the daemon share it). Returns the points
 * that are FINAL and must be written to the filtered trace and queued for the history upload; the
 * current position (pos.bin) is not touched here.
 */
object TraceRecorder {

    fun params(context: Context) = TraceThinning.Params(
        minDistM = SecureStore.loadTraceThinMinDistM(context).toDouble(),
        turnDeg = SecureStore.loadTraceThinTurnDeg(context).toDouble(),
        minSegmentM = SecureStore.loadTraceThinMinSegmentM(context).toDouble(),
        maxHoldMs = SecureStore.loadTraceThinMaxHoldMs(context),
    )

    /** True when the vehicle state thins the trace (setting above 0). */
    fun thinningActive(context: Context, vehicle: Boolean): Boolean = vehicle && params(context).enabled

    /** Offers a newly accepted point; returns the points to record now (possibly none, possibly two). */
    @Synchronized
    fun offer(context: Context, geojson: String, vehicle: Boolean): List<String> {
        val fix = PositionGate.parse(geojson) ?: return listOf(geojson)
        val state = TraceThinning.fromJson(SecureStore.loadTraceThinState(context))
        val out = TraceThinning.offer(state, TraceThinning.Pt(fix.lat, fix.lon, fix.timeMs, geojson), vehicle, params(context))
        SecureStore.saveTraceThinState(context, TraceThinning.toJson(out.state))
        // The previous tail was replaced without being stored: one point thinned out.
        val old = state.pending
        if (old != null && out.store.none { it === old } && out.state.pending !== old) UsageStats.global.thinnedOut(1)
        return out.store.map { it.json }
    }
}
