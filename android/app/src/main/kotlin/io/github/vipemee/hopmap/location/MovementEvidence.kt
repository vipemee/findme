package io.github.vipemee.hopmap.location

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore

/**
 * F11: runtime wrapper of [ImpliedSpeed]. Loads the thresholds from the settings and the window
 * of good fixes from the persisted prefs (the foreground service and the daemon share it).
 *
 * A fix enters the window only if it is a real GPS fix, accurate enough AND accepted by the F2
 * rule ([PositionGate.check] with commit = false), so a rejected or non-GPS fix never feeds the
 * movement state.
 */
object MovementEvidence {

    fun paramsOf(context: Context) = ImpliedSpeed.Params(
        maxAccM = SecureStore.loadImpliedGoodAccM(context),
        windowSize = SecureStore.loadImpliedWindow(context),
        gapMs = SecureStore.loadImpliedGapMs(context),
        gapMaxSpanMs = SecureStore.loadImpliedGapMaxMs(context),
        maxSpeedMps = SecureStore.loadMaxSpeedMps(context),
        minPairs = SecureStore.loadImpliedMinPairs(context),
    )

    /** Evidence from [geojson] (the fresh fix, not yet stamped with the new state). Never throws. */
    @Synchronized
    fun observe(context: Context, geojson: String): ImpliedSpeed.Evidence {
        return try {
            val p = paramsOf(context)
            if (p.windowSize <= 0) return ImpliedSpeed.Evidence()
            val fix = PositionGate.parse(geojson) ?: return ImpliedSpeed.Evidence()
            if (!fix.gps || !ImpliedSpeed.isGood(fix.accM, p)) return ImpliedSpeed.Evidence()
            if (PositionGate.check(context, geojson, commit = false) != PositionAcceptance.Verdict.ACCEPT) return ImpliedSpeed.Evidence()
            val window = ImpliedSpeed.fromJson(SecureStore.loadGoodFixWindow(context))
            val (next, evidence) = ImpliedSpeed.observe(window, ImpliedSpeed.Good(fix.lat, fix.lon, fix.timeMs, fix.accM ?: p.maxAccM), p)
            SecureStore.saveGoodFixWindow(context, ImpliedSpeed.toJson(next))
            evidence
        } catch (e: Exception) {
            ImpliedSpeed.Evidence()
        }
    }

    /** The gap class to stamp on the point after a gap ("vehicle", "walking") or null. */
    fun gapClass(context: Context, e: ImpliedSpeed.Evidence): String? =
        ImpliedSpeed.classifyGap(e.gapSpeedMps, SecureStore.loadVehicleSpeedMps(context), SecureStore.loadWalkingSpeedMps(context))
}
