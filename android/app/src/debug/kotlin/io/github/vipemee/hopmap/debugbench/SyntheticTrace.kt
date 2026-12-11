package io.github.vipemee.hopmap.debugbench

import org.json.JSONObject
import java.util.Random

/** Synthetic traces for the benchmark: invented coordinates in an arbitrary place, never real data. */
object SyntheticTrace {
    class Result(val filtered: List<String>, val raw: List<String>)

    private fun iso(ms: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(ms))

    private fun point(lat: Double, lon: Double, ms: Long, acc: Double, provider: String, movement: String, extra: JSONObject? = null): String {
        val p = JSONObject().put("timestamp", iso(ms)).put("accuracy_m", acc).put("provider", provider)
            .put("sampling_interval_ms", 5000).put("movement", movement).put("synthetic", true)
        if (extra != null) for (k in extra.keys()) p.put(k, extra.get(k))
        return JSONObject().put("type", "Feature").put("properties", p)
            .put("geometry", JSONObject().put("type", "Point").put("coordinates", org.json.JSONArray().put(lon).put(lat))).toString()
    }

    /** About 900 filtered and 1600 raw points per day for [days] days ending at [endMs]. */
    fun generate(days: Int, endMs: Long): Result {
        val rnd = Random(42)
        val filtered = ArrayList<String>()
        val raw = ArrayList<String>()
        val homeLat = 10.0
        val homeLon = -30.0
        val start = endMs - days * 86_400_000L
        for (d in 0 until days) {
            val dayStart = start + d * 86_400_000L
            var lat = homeLat; var lon = homeLon
            fun emit(t: Long, acc: Double, prov: String, mv: String) {
                val g = point(lat, lon, t, acc, prov, mv)
                raw.add(g)
                if (acc < 30) filtered.add(g)
            }
            // Night: a few points at home.
            for (i in 0 until 6) emit(dayStart + i * 3_600_000L, 12.0, "gps", "stopped")
            // Two vehicle trips (25 min each at 5 s) + two walks (15 min at 15 s) + stops.
            for (trip in 0 until 2) {
                var t = dayStart + (if (trip == 0) 8 else 17) * 3_600_000L
                var heading = rnd.nextDouble() * 360
                for (i in 0 until 300) {
                    heading += rnd.nextGaussian() * 6
                    val v = 10.0 + rnd.nextGaussian() * 2
                    lat += Math.cos(Math.toRadians(heading)) * v * 5 / 111_320.0
                    lon += Math.sin(Math.toRadians(heading)) * v * 5 / (111_320.0 * Math.cos(Math.toRadians(lat)))
                    t += 5_000
                    emit(t, 4.0 + rnd.nextDouble() * 10, "gps", "vehicle")
                    if (i % 4 == 0) { // raw only: coarse or rejected fixes
                        val g = point(lat + 0.01, lon + 0.01, t + 1500, 800.0 + rnd.nextDouble() * 2000, "network", "vehicle")
                        raw.add(g)
                    }
                }
                for (i in 0 until 60) {
                    lat += 1.3 * 15 / 111_320.0 * Math.cos(Math.toRadians(heading))
                    lon += 1.3 * 15 / 111_320.0 * Math.sin(Math.toRadians(heading))
                    t += 15_000
                    emit(t, 6.0 + rnd.nextDouble() * 8, "gps", "walking")
                }
                for (i in 0 until 40) { t += 60_000; emit(t, 8.0 + rnd.nextDouble() * 10, "gps", "stopped") }
            }
        }
        return Result(filtered, raw)
    }
}
