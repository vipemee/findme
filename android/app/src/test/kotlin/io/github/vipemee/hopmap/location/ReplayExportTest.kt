package io.github.vipemee.hopmap.location

import io.github.vipemee.hopmap.location.PositionAcceptance.State
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * LOCAL-ONLY replay check (skipped unless HOPMAP_REPLAY_FILE points to an app export JSON, which
 * is private data and is never committed). Replays the filtered and the raw trace through the
 * acceptance rule and prints COUNTS AND INDEXES only (1-based, as in the viewer), no coordinates.
 */
class ReplayExportTest {

    private val params = PositionAcceptance.Params(
        maxAccuracyM = 100f, maxSpeedMps = 40f, nonGpsMaxSpeedMps = 10f,
        gpsGuardMs = 600_000L, staleRepeatMs = 120_000L,
        duplicateWindowMs = 2_000L, duplicateDistM = 1.0, outOfOrderToleranceMs = 5_000L,
    )

    private fun movementOf(o: JSONObject) =
        MovementState.fromLabel(o.optJSONObject("properties")?.optString("movement", "")?.ifEmpty { null })

    private fun replay(name: String, arr: JSONArray, ordered: Boolean) {
        var s = State()
        val rejectedIdx = mutableListOf<Int>()
        val reasons = sortedMapOf<String, Int>()
        var gpsTotal = 0
        var gpsRejected = 0
        var nonGpsAccepted = 0
        var accepted = 0
        var olderOnly = 0
        val order = (0 until arr.length()).toList().let { idx ->
            if (!ordered) idx else idx.sortedBy { PositionGate.parse(arr.getJSONObject(it))?.timeMs ?: Long.MAX_VALUE }
        }
        for (i in order) {
            val o = arr.getJSONObject(i)
            val fix = PositionGate.parse(o) ?: continue // events (null geometry)
            val v = PositionAcceptance.evaluate(s, fix, movementOf(o), params)
            s = PositionAcceptance.advance(s, fix, v)
            if (fix.gps) gpsTotal++
            if (v.accepted) {
                accepted++
                if (!fix.gps) nonGpsAccepted++
                if (v == PositionAcceptance.Verdict.ACCEPT_OLDER) olderOnly++
            } else {
                rejectedIdx += i + 1
                reasons.merge(v.name, 1, Int::plus)
                if (fix.gps) gpsRejected++
            }
        }
        println("REPLAY[$name] positions=${accepted + rejectedIdx.size} accepted=$accepted (older-only=$olderOnly) rejected=${rejectedIdx.size} " +
            "gps_total=$gpsTotal gps_rejected=$gpsRejected nonGps_accepted=$nonGpsAccepted reasons=$reasons")
        println("REPLAY[$name] rejected indexes (1-based): ${rejectedIdx.sorted()}")
    }

    @Test
    fun replayLocalExport() {
        val path = System.getenv("HOPMAP_REPLAY_FILE")
        assumeTrue("HOPMAP_REPLAY_FILE not set", !path.isNullOrEmpty() && File(path).isFile)
        val root = JSONObject(File(path!!).readText(Charsets.UTF_8))
        val filtered = root.getJSONArray("traceFiltered")
        println("REPLAY filtered=${filtered.length()} raw=${root.getJSONArray("traceRaw").length()}")
        replay("filtered, file order", filtered, ordered = false)
        replay("filtered, time order", filtered, ordered = true)
        replay("raw, time order", root.getJSONArray("traceRaw"), ordered = true)
        // Specific indexes of the owner's report
        var s = State()
        val bad = (371..377) + (773..775)
        val verdicts = mutableMapOf<Int, PositionAcceptance.Verdict>()
        for (i in 0 until filtered.length()) {
            val o = filtered.getJSONObject(i)
            val fix = PositionGate.parse(o) ?: continue
            val v = PositionAcceptance.evaluate(s, fix, movementOf(o), params)
            s = PositionAcceptance.advance(s, fix, v)
            verdicts[i + 1] = v
        }
        println("REPLAY targets rejected: " + bad.filter { verdicts[it]?.accepted == false } + " ; still accepted: " + bad.filter { verdicts[it]?.accepted == true })
    }
}
