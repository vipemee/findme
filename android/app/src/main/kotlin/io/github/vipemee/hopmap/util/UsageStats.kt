package io.github.vipemee.hopmap.util

import org.json.JSONObject

/**
 * F1-3: cheap hourly usage counters, to find out where the battery goes.
 *
 * Counters live in memory only and are written to the diagnostic log as ONE line (and cleared)
 * when an event arrives more than [intervalMs] after the last flush: no timer, no alarm, no extra
 * wake-up. If the process is killed, the partial hour is lost (acceptable for a diagnostic).
 * Nothing here ever holds a position, a login or a URL: only counts, durations and byte totals.
 */
class UsageStats(
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val sink: (String) -> Unit = { LogFile.log("UsageStats", it) },
    @Volatile var intervalMs: Long = 3_600_000L,
) {
    private var windowStartMs = nowMs()
    private var cycles = 0
    private var cyclesBySource = LinkedHashMap<String, Int>()
    private var gnssWindowMs = 0L
    private var gnssContinuousSinceMs = 0L // 0 = off
    private var alarmWakes = 0
    private var rawCoarseNotStored = 0 // F4-4: coarse measurements counted but not stored in the raw trace
    private var thinnedOut = 0 // F4-3: vehicle points dropped by the thinning
    private val http = LinkedHashMap<String, LongArray>() // kind -> [count, bytesOut, bytesIn]
    private val stateMs = LinkedHashMap<String, Long>()
    private var currentState: String? = null
    // F9-7: per-day upload counters by kind (own window of dayIntervalMs, separate from the hourly one).
    @Volatile var dayIntervalMs: Long = 86_400_000L
    private var dayStartMs = nowMs()
    private val dayUploads = LinkedHashMap<String, LongArray>() // kind -> [requests, bytes out]
    private var dayChecks = 0L
    private var dayChecksBytes = 0L
    private var daySlotsWithUpload = 0
    private var stateSinceMs = 0L

    /** One location acquisition. [source] = "continuous", "borrowed" or "fresh". */
    @Synchronized fun locationCycle(source: String) {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        cycles++
        cyclesBySource[source] = (cyclesBySource[source] ?: 0) + 1
    }

    /** GNSS powered for a bounded acquisition window of [ms]. */
    @Synchronized fun gnssWindow(ms: Long) {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        gnssWindowMs += ms.coerceAtLeast(0L)
    }

    @Synchronized fun continuousGnss(on: Boolean) {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        val now = nowMs()
        if (on && gnssContinuousSinceMs == 0L) gnssContinuousSinceMs = now
        if (!on && gnssContinuousSinceMs != 0L) {
            gnssWindowMs += now - gnssContinuousSinceMs
            gnssContinuousSinceMs = 0L
        }
    }

    @Synchronized fun alarmWake() {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        alarmWakes++
    }

    /** F4-4: a coarse measurement was not stored in the raw trace. */
    @Synchronized fun rawCoarseNotStored() {
        maybeFlush()
        rawCoarseNotStored++
    }

    /** F4-3: [n] vehicle points were dropped by the thinning (not stored, not queued). */
    @Synchronized fun thinnedOut(n: Int) {
        maybeFlush()
        thinnedOut += n
    }

    @Synchronized fun httpRequest(kind: String, bytesOut: Long, bytesIn: Long) {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        val a = http.getOrPut(kind) { LongArray(3) }
        a[0]++
        a[1] += bytesOut.coerceAtLeast(0L)
        a[2] += bytesIn.coerceAtLeast(0L)
        // F9-7: uploads of the day by kind (successful or not, the bytes left the phone).
        if (kind.startsWith("PUT:")) {
            val u = dayUploads.getOrPut(uploadKind(kind)) { LongArray(2) }
            u[0]++
            u[1] += bytesOut.coerceAtLeast(0L)
        }
    }

    /** F9-7: a slot that really uploaded something (counted once per slot, not per request). */
    @Synchronized fun uploadSlot() {
        maybeFlush()
        daySlotsWithUpload++
    }

    /** F9-7: one conditional check request (the F6 watch request). */
    @Synchronized fun check(bytesOut: Long, bytesIn: Long) {
        maybeFlush()
        dayChecks++
        dayChecksBytes += bytesOut.coerceAtLeast(0L) + bytesIn.coerceAtLeast(0L)
    }

    private fun uploadKind(httpKind: String): String = when (httpKind.substringAfter(':').substringBefore('(')) {
        "pos" -> "position"
        "hist" -> "history"
        "viewer" -> "viewer_copy"
        "status" -> "status"
        "watch" -> "watch"
        else -> "other"
    }

    private fun flushDay(now: Long) {
        var n = 0L; var bytes = 0L
        for (u in dayUploads.values) { n += u[0]; bytes += u[1] }
        val sb = StringBuilder("daily upload counters over ${(now - dayStartMs) / 3_600_000} h: ")
        sb.append("uploads=$n slots_with_upload=$daySlotsWithUpload bytes_out=${bytes}B")
        if (dayUploads.isNotEmpty()) sb.append(dayUploads.entries.joinToString(prefix = " [", postfix = "]", separator = " ") { "${it.key}:${it.value[0]}/${it.value[1]}B" })
        sb.append(" checks=$dayChecks check_bytes=${dayChecksBytes}B")
        sink(sb.toString())
        dayStartMs = now
        dayUploads.clear()
        dayChecks = 0L
        dayChecksBytes = 0L
        daySlotsWithUpload = 0
    }

    /** The movement state was (re)written; time is attributed to the previous state. */
    @Synchronized fun movementState(state: String) {
        maybeFlush() // the closing window is written first: this event belongs to the new one
        val now = nowMs()
        accrueState(now)
        currentState = state
        stateSinceMs = now
    }

    private fun accrueState(now: Long) {
        val s = currentState ?: return
        if (now > stateSinceMs) stateMs[s] = (stateMs[s] ?: 0L) + (now - stateSinceMs)
        stateSinceMs = now
    }

    private fun maybeFlush() {
        val now = nowMs()
        if (now - dayStartMs >= dayIntervalMs) flushDay(now)
        if (now - windowStartMs >= intervalMs) flush(now)
    }

    /** Writes the line and starts a new window. */
    @Synchronized fun flush(now: Long = nowMs()) {
        val line = formatLine(now)
        sink(line)
        windowStartMs = now
        cycles = 0
        cyclesBySource = LinkedHashMap()
        gnssWindowMs = 0L
        if (gnssContinuousSinceMs != 0L) gnssContinuousSinceMs = now
        alarmWakes = 0
        rawCoarseNotStored = 0
        thinnedOut = 0
        http.clear()
        stateMs.clear()
        if (currentState != null) stateSinceMs = now
    }

    private fun gnssTotalMs(now: Long) =
        gnssWindowMs + if (gnssContinuousSinceMs != 0L) now - gnssContinuousSinceMs else 0L

    private fun formatLine(now: Long): String {
        accrueState(now)
        val sb = StringBuilder("hourly counters over ${(now - windowStartMs) / 60_000} min: ")
        sb.append("location_cycles=$cycles")
        if (cyclesBySource.isNotEmpty()) sb.append(cyclesBySource.entries.joinToString(prefix = " (", postfix = ")", separator = " ") { "${it.key}=${it.value}" })
        sb.append(" gnss_on_min=").append(fmt1(gnssTotalMs(now) / 60_000.0))
        sb.append(" alarm_wakes=$alarmWakes")
        if (rawCoarseNotStored > 0) sb.append(" raw_coarse_not_stored=$rawCoarseNotStored")
        if (thinnedOut > 0) sb.append(" vehicle_points_thinned=$thinnedOut")
        var n = 0L; var out = 0L; var inn = 0L
        for (a in http.values) { n += a[0]; out += a[1]; inn += a[2] }
        sb.append(" http=$n out=${out}B in=${inn}B")
        if (http.isNotEmpty()) sb.append(http.entries.joinToString(prefix = " [", postfix = "]", separator = " ") { "${it.key}:${it.value[0]}" })
        if (stateMs.isNotEmpty()) sb.append(" state_min=").append(stateMs.entries.joinToString(",") { "${it.key}:${fmt1(it.value / 60_000.0)}" })
        return sb.toString()
    }

    /** Counters of the current (unflushed) window, for the export. */
    @Synchronized fun snapshotJson(): JSONObject {
        val now = nowMs()
        accrueState(now)
        return JSONObject().apply {
            put("windowMinutes", (now - windowStartMs) / 60_000)
            put("locationCycles", cycles)
            put("gnssOnMinutes", gnssTotalMs(now) / 60_000.0)
            put("alarmWakes", alarmWakes)
            put("rawCoarseNotStored", rawCoarseNotStored)
            put("vehiclePointsThinned", thinnedOut)
            put("http", JSONObject().also { h ->
                for ((k, a) in http) h.put(k, JSONObject().put("count", a[0]).put("bytesOut", a[1]).put("bytesIn", a[2]))
            })
            put("stateMinutes", JSONObject().also { s -> for ((k, v) in stateMs) s.put(k, v / 60_000.0) })
            put("uploadsToday", JSONObject().also { d ->
                d.put("windowHours", (now - dayStartMs) / 3_600_000)
                d.put("slotsWithUpload", daySlotsWithUpload)
                d.put("checks", dayChecks)
                d.put("checkBytes", dayChecksBytes)
                for ((k, u) in dayUploads) d.put(k, JSONObject().put("requests", u[0]).put("bytesOut", u[1]))
            })
        }
    }

    private fun fmt1(v: Double) = String.format(java.util.Locale.US, "%.1f", v)

    companion object {
        /** Process-wide instance used by the app. */
        val global = UsageStats()

        /** Short, path-free category of a request, for the counters ("PUT:pos", "PROPFIND:dav", "POST:ocs"). */
        fun httpKind(method: String, path: String): String {
            val p = path.lowercase()
            val cat = when {
                "/ocs/" in p -> "ocs"
                "/login/" in p || "/index.php" in p -> "login"
                "keystore.sealed" in p || "viewer-delta" in p -> "viewer"
                "watch.req" in p || "/watch/" in p -> "watch"
                "status.sealed" in p -> "status"
                "/pos" in p -> "pos"
                "/hist" in p -> "hist"
                "/mls" in p -> "mls"
                else -> "dav"
            }
            return "$method:$cat"
        }
    }
}
