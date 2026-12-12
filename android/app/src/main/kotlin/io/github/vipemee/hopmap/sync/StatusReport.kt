package io.github.vipemee.hopmap.sync

import org.json.JSONObject

/**
 * F10 / F6: the status the phone announces (pure, unit-tested). Contract: docs/STATUS-REPORT.md.
 * It carries no coordinates except the single `fix` of a watch answer, and is always sealed
 * (solo: [WatchSeal] kind 2 in `status.sealed`; group: inside the MLS position payload).
 */
object StatusReport {

    const val VERSION = 1
    const val KIND = "status"

    // reason codes (docs/STATUS-REPORT.md section 4)
    const val NONE = "none"
    const val STILL = "still"
    const val NIGHT_QUIET = "night_quiet"
    const val LOCATION_OFF = "location_off"
    const val NO_NETWORK = "no_network"
    const val BATTERY_SAVER = "battery_saver"
    const val PERMISSION_MISSING = "permission_missing"
    const val RECORDING_DISABLED = "recording_disabled"
    const val LAST_GASP = "last_gasp"

    /** Reporting priority, most informative first. */
    val PRIORITY = listOf(LAST_GASP, PERMISSION_MISSING, LOCATION_OFF, RECORDING_DISABLED, BATTERY_SAVER, NO_NETWORK, NIGHT_QUIET, STILL, NONE)

    // modes
    const val NORMAL = "normal"
    const val WATCHED = "watched"
    const val NIGHT = "night"

    class Watch(val req: String, val state: String, val until: Long, val answeredAt: Long)
    class Fix(val t: Long, val lat: Double, val lon: Double, val accM: Double)
    class Battery(val pct: Int, val charging: Boolean)

    class Status(
        val seq: Long,
        val at: Long,
        val app: String,
        /** `still`, `walking` or `vehicle`. */
        val state: String,
        val stillSince: Long,
        val lastFixAt: Long,
        val lastFixAccM: Double,
        val declaredMs: Long,
        val nextNewsBy: Long,
        val mode: String,
        val reason: String,
        val reasonSince: Long,
        val gasp: String?,
        val watch: Watch?,
        val fix: Fix?,
        val battery: Battery?,
    )

    /** `slack = max(minSlackMs, percent of declaredMs)`; nextNewsBy = at + declaredMs + slack (STATUS-REPORT.md section 3). */
    fun nextNewsBy(atMs: Long, declaredMs: Long, slackPercent: Int, minSlackMs: Long): Long =
        atMs + declaredMs + maxOf(minSlackMs, declaredMs * slackPercent / 100)

    /** The movement label of the state machine as the contract names it. */
    fun stateOf(movementLabel: String): String = when (movementLabel) {
        "stopped" -> "still"
        "vehicle" -> "vehicle"
        else -> "walking"
    }

    class ReasonInput(
        val lastGasp: Boolean = false,
        val permissionMissing: Boolean = false,
        val locationOff: Boolean = false,
        val recordingDisabled: Boolean = false,
        val batterySaver: Boolean = false,
        val noNetwork: Boolean = false,
        val nightMode: Boolean = false,
        val still: Boolean = false,
    )

    /** The single reason to report, by [PRIORITY]. */
    fun reasonOf(i: ReasonInput): String = when {
        i.lastGasp -> LAST_GASP
        i.permissionMissing -> PERMISSION_MISSING
        i.locationOff -> LOCATION_OFF
        i.recordingDisabled -> RECORDING_DISABLED
        i.batterySaver -> BATTERY_SAVER
        i.noNetwork -> NO_NETWORK
        i.nightMode && i.still -> NIGHT_QUIET
        i.still -> STILL
        else -> NONE
    }

    fun toJson(s: Status, pad: Int = 256): String {
        val o = JSONObject().put("v", VERSION).put("kind", KIND).put("seq", s.seq).put("at", s.at)
            .put("state", s.state).put("declaredMs", s.declaredMs).put("nextNewsBy", s.nextNewsBy)
            .put("mode", s.mode).put("reason", s.reason)
        if (s.app.isNotEmpty()) o.put("app", s.app)
        if (s.state == "still" && s.stillSince > 0L) o.put("stillSince", s.stillSince)
        if (s.lastFixAt > 0L) { o.put("lastFixAt", s.lastFixAt); if (!s.lastFixAccM.isNaN()) o.put("lastFixAccM", s.lastFixAccM) }
        if (s.reasonSince > 0L) o.put("reasonSince", s.reasonSince)
        if (s.gasp != null) o.put("gasp", s.gasp)
        s.watch?.let { o.put("watch", JSONObject().put("req", it.req).put("state", it.state).put("until", it.until).apply { if (it.answeredAt > 0L) put("answeredAt", it.answeredAt) }) }
        s.fix?.let { o.put("fix", JSONObject().put("t", it.t).put("lat", it.lat).put("lon", it.lon).put("accM", it.accM)) }
        s.battery?.let { o.put("battery", JSONObject().put("pct", it.pct).put("charging", it.charging)) }
        return io.github.vipemee.hopmap.util.Padding.padJson(o.toString(), pad)
    }

    /** null for anything that is not a v1 status (a newer version is ignored by a v1 reader). */
    fun fromJson(json: String): Status? = try {
        val o = JSONObject(json)
        if (o.optInt("v", 0) != VERSION || o.optString("kind") != KIND) null else Status(
            seq = o.getLong("seq"), at = o.getLong("at"), app = o.optString("app", ""),
            state = o.getString("state"), stillSince = o.optLong("stillSince", 0L),
            lastFixAt = o.optLong("lastFixAt", 0L), lastFixAccM = o.optDouble("lastFixAccM", Double.NaN),
            declaredMs = o.getLong("declaredMs"), nextNewsBy = o.getLong("nextNewsBy"),
            mode = o.getString("mode"), reason = o.getString("reason"), reasonSince = o.optLong("reasonSince", 0L),
            gasp = o.optString("gasp", "").ifEmpty { null },
            watch = o.optJSONObject("watch")?.let { Watch(it.optString("req"), it.optString("state"), it.optLong("until"), it.optLong("answeredAt", 0L)) },
            fix = o.optJSONObject("fix")?.let { Fix(it.optLong("t"), it.optDouble("lat"), it.optDouble("lon"), it.optDouble("accM")) },
            battery = o.optJSONObject("battery")?.let { Battery(it.optInt("pct"), it.optBoolean("charging")) },
        )
    } catch (e: Exception) {
        null
    }

    /** Is a new status worth writing? Same meaningful content (everything but seq, at, nextNewsBy) and the promise still valid = no. */
    fun needsWrite(previous: Status?, next: Status, nowMs: Long): Boolean {
        if (previous == null) return true
        if (nowMs >= previous.at + previous.declaredMs) return true // the declared promise (without its slack) runs out
        return previous.state != next.state || previous.reason != next.reason || previous.mode != next.mode ||
            previous.gasp != next.gasp || previous.watch?.state != next.watch?.state || previous.watch?.req != next.watch?.req ||
            previous.declaredMs != next.declaredMs || next.fix != null
    }
}
