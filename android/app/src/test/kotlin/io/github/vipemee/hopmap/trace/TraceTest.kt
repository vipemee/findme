package io.github.vipemee.hopmap.trace

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F4: simplification, thinning and raw retention, on SYNTHETIC coordinates only. */
class TraceTest {

    private val lat0 = 10.0
    private val lon0 = -30.0
    private fun north(m: Double) = lat0 + m / 111_320.0
    private fun east(m: Double) = lon0 + m / (111_320.0 * Math.cos(Math.toRadians(lat0)))

    // ---------------------------------------------------------------- F4-2 simplification

    @Test
    fun `straight line collapses to its two ends`() {
        val pts = (0..1000).map { TraceGeometry.P(north(it * 10.0), lon0, 5.0) }
        val s = TraceGeometry.simplify(pts, 10.0)
        assertEquals(2, s.size)
        assertEquals(pts.first(), s.first())
        assertEquals(pts.last(), s.last())
    }

    @Test
    fun `corner is kept and noise below the tolerance is dropped`() {
        val pts = ArrayList<TraceGeometry.P>()
        // 500 m north with 3 m sideways noise, then 500 m east with noise.
        for (i in 0..50) pts.add(TraceGeometry.P(north(i * 10.0), east(if (i % 2 == 0) 3.0 else -3.0), 5.0))
        for (i in 1..50) pts.add(TraceGeometry.P(north(500.0 + if (i % 2 == 0) 3.0 else -3.0), east(i * 10.0), 5.0))
        val s = TraceGeometry.simplify(pts, 10.0)
        assertTrue("size ${s.size}", s.size in 3..5)
        // The corner (500 m north, ~0 east) is among the kept points.
        assertTrue(s.any { Math.abs(it.lat - north(500.0)) < 0.0001 && Math.abs(it.lon - lon0) < 0.0001 })
    }

    @Test
    fun `cap grows the tolerance until the line fits`() {
        // A zigzag of 20 m amplitude over 5000 points: 10 m tolerance keeps almost all, the cap forces fewer.
        val pts = (0 until 5000).map { TraceGeometry.P(north(it * 5.0), east(if (it % 2 == 0) 20.0 else -20.0 + (it % 50)), 5.0) }
        val free = TraceGeometry.simplify(pts, 10.0)
        val capped = TraceGeometry.simplifyCapped(pts, 10.0, 500)
        assertTrue(free.size > 500)
        assertTrue("capped ${capped.size}", capped.size <= 500)
        assertEquals(pts.first(), capped.first())
        assertEquals(pts.last(), capped.last())
    }

    @Test
    fun `thirty days of vehicle trips simplify to a small fraction and compute stays fast`() {
        val pts = ArrayList<TraceGeometry.P>()
        var lat = lat0; var lon = lon0; var h = 0.0
        val rnd = java.util.Random(7)
        repeat(30 * 800) {
            h += rnd.nextGaussian() * 3
            lat += Math.cos(Math.toRadians(h)) * 50 / 111_320.0
            lon += Math.sin(Math.toRadians(h)) * 50 / (111_320.0 * Math.cos(Math.toRadians(lat)))
            pts.add(TraceGeometry.P(lat, lon, 8.0))
        }
        val t0 = System.nanoTime()
        val r = TraceGeometry.compute(pts, TraceGeometry.Params(10.0, 4000, 20_000, 300.0))!!
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(24_000, r.pointCount)
        assertTrue("line ${r.lineCount}", r.lineCount <= 4000)
        assertTrue("compute took $ms ms", ms < 5_000)
        assertTrue(r.lineJson.startsWith("{\"type\":\"Feature\""))
        assertTrue(r.latHalf > 0 && r.lonHalf > 0)
    }

    @Test
    fun `detail line is capped to the newest points and events are skipped`() {
        val arr = JSONArray()
        for (i in 0 until 30) arr.put(feature(north(i * 100.0), lon0, 5.0))
        arr.put(JSONObject().put("type", "Feature").put("geometry", JSONObject.NULL).put("properties", JSONObject().put("event", "x")))
        val r = TraceGeometry.compute(arr, TraceGeometry.Params(10.0, 100, 10, 300.0))!!
        assertEquals(30, r.pointCount)
        assertEquals(10, r.detailJson.split("],[").size)
    }

    private fun feature(lat: Double, lon: Double, acc: Double): JSONObject = JSONObject()
        .put("type", "Feature")
        .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(lon).put(lat)))
        .put("properties", JSONObject().put("accuracy_m", acc).put("timestamp", "2026-01-01T00:00:00.000Z"))

    // ---------------------------------------------------------------- F4-3 thinning

    private val tp = TraceThinning.Params(minDistM = 25.0, turnDeg = 20.0, minSegmentM = 3.0, maxHoldMs = 120_000L)
    private fun pt(lat: Double, lon: Double, tSec: Long) = TraceThinning.Pt(lat, lon, tSec * 1000, "{\"t\":$tSec}")

    private fun run(points: List<TraceThinning.Pt>, vehicle: Boolean = true): Pair<List<TraceThinning.Pt>, TraceThinning.State> {
        var s = TraceThinning.State()
        val stored = ArrayList<TraceThinning.Pt>()
        for (p in points) {
            val o = TraceThinning.offer(s, p, vehicle, tp)
            stored.addAll(o.store)
            s = o.state
        }
        return Pair(stored, s)
    }

    @Test
    fun `straight drive at 10 m per s stores every 3rd point not every 5 s point`() {
        // 5 s fixes, 50 m apart: every point is beyond 25 m, so each is stored (distance rule). Use 2 m/s*5 = 10 m: every 3rd.
        val slow = (0..60).map { pt(north(it * 10.0), lon0, it * 5L) }
        val (stored, state) = run(slow)
        assertTrue("stored ${stored.size}", stored.size in 20..24)
        assertNotNull(state.last)
        // Stored points are never the held-back tail.
        val tail = state.pending
        if (tail != null) assertFalse(stored.any { it === tail })
    }

    @Test
    fun `a corner is stored with the pending point`() {
        // 100 m north in 4 m steps (below the 25 m rule per step), then 100 m east.
        val pts = ArrayList<TraceThinning.Pt>()
        var t = 0L
        for (i in 0..24) pts.add(pt(north(i * 4.0), lon0, t++ * 5))
        for (i in 1..25) pts.add(pt(north(96.0), east(i * 4.0), t++ * 5))
        val (stored, _) = run(pts)
        val corner = stored.any { Math.abs(it.lat - north(96.0)) < 0.00002 && Math.abs(it.lon - lon0) < 0.00002 }
        assertTrue("corner stored", corner)
        assertTrue("stored ${stored.size} of ${pts.size}", stored.size < pts.size / 2)
    }

    @Test
    fun `crawling with noisy direction does not store corners`() {
        // 1 m jitter while moving 0.5 m per step: segments below minSegmentM never count as turns.
        val pts = (0..40).map { pt(north(it * 0.5), east(if (it % 2 == 0) 1.0 else -1.0), it * 5L) }
        val (stored, _) = run(pts)
        assertTrue("stored ${stored.size}", stored.size <= 6)
    }

    @Test
    fun `a stop in a vehicle still stores a point every maxHold`() {
        val pts = (0..60).map { pt(lat0, lon0, it * 10L) } // 10 min standing
        val (stored, _) = run(pts)
        assertTrue("stored ${stored.size}", stored.size in 4..7)
    }

    @Test
    fun `leaving the vehicle flushes the held-back point`() {
        var s = TraceThinning.State()
        for (i in 0..3) s = TraceThinning.offer(s, pt(north(i * 4.0), lon0, i * 5L), true, tp).state
        val tail = s.pending
        assertNotNull(tail)
        val o = TraceThinning.offer(s, pt(north(40.0), lon0, 30), false, tp)
        assertEquals(2, o.store.size)
        assertTrue(o.store[0] === tail)
        assertEquals(null, o.state.pending)
    }

    @Test
    fun `thinning off stores every point`() {
        val off = TraceThinning.Params(0.0, 20.0, 5.0, 120_000L)
        var s = TraceThinning.State()
        var n = 0
        for (i in 0..20) { val o = TraceThinning.offer(s, pt(north(i * 1.0), lon0, i * 5L), true, off); n += o.store.size; s = o.state }
        assertEquals(21, n)
    }

    @Test
    fun `thinning state survives persistence`() {
        var s = TraceThinning.State()
        for (i in 0..3) s = TraceThinning.offer(s, pt(north(i * 4.0), lon0, i * 5L), true, tp).state
        val back = TraceThinning.fromJson(TraceThinning.toJson(s))
        assertEquals(s.last!!.json, back.last!!.json)
        assertEquals(s.pending!!.json, back.pending!!.json)
        assertEquals(null, TraceThinning.fromJson("garbage").last)
    }

    // ---------------------------------------------------------------- F4-4 raw retention

    private fun raw(acc: Double?, geometry: Boolean = true): String {
        val p = JSONObject().put("timestamp", "2026-01-01T00:00:00.000Z")
        if (acc != null) p.put("accuracy_m", acc)
        val o = JSONObject().put("type", "Feature").put("properties", p)
        if (geometry) o.put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(lon0).put(lat0)))
        else o.put("geometry", JSONObject.NULL)
        return o.toString()
    }

    @Test
    fun `coarse measurements are not stored in the raw trace but events and unknown accuracy are`() {
        assertTrue(RawPolicy.isCoarse(raw(850.0), 100f))
        assertFalse(RawPolicy.isCoarse(raw(100.0), 100f))
        assertFalse(RawPolicy.isCoarse(raw(12.0), 100f))
        assertFalse(RawPolicy.isCoarse(raw(null), 100f))
        assertFalse(RawPolicy.isCoarse(raw(5000.0, geometry = false), 100f))
        assertFalse(RawPolicy.isCoarse("not json", 100f))
        assertFalse(RawPolicy.isCoarse(raw(850.0), 0f)) // 0 = store all
    }

    @Test
    fun `raw retention is the shorter of the two settings`() {
        assertEquals(7, RawPolicy.retentionDays(30, 7))
        assertEquals(3, RawPolicy.retentionDays(3, 7))
        assertEquals(30, RawPolicy.retentionDays(30, 0))
        assertEquals(7, RawPolicy.retentionDays(0, 7))
    }

    // ---------------------------------------------------------------- F4-5 export

    private fun timed(lat: Double, lon: Double, tSec: Long, extra: JSONObject? = null): JSONObject {
        val f = JSONObject()
            .put("type", "Feature")
            .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray().put(lon + 0.123456789).put(lat + 0.987654321)))
            .put("properties", JSONObject()
                .put("timestamp", String.format("2026-01-01T%02d:%02d:%02d.000Z", tSec / 3600, (tSec / 60) % 60, tSec % 60))
                .put("accuracy_m", 8.725278).put("provider", "gps").put("movement", "vehicle").put("speed_mps", 12.3456))
        if (extra != null) for (k in extra.keys()) f.getJSONObject("properties").put(k, extra.get(k))
        return f
    }

    @Test
    fun `compact rounds coordinates and accuracy but keeps the keys`() {
        val c = TraceExport.compact(timed(lat0, lon0, 0))
        val coords = c.getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(lon0 + 0.123456789, coords.getDouble(0), 0.0000006)
        assertTrue(c.toString().contains("-29.876543")) // 6 decimals
        assertEquals(8.7, c.getJSONObject("properties").getDouble("accuracy_m"), 0.0001)
        assertEquals(12.35, c.getJSONObject("properties").getDouble("speed_mps"), 0.0001)
        assertTrue(c.getJSONObject("properties").has("timestamp"))
        assertEquals("Feature", c.getString("type"))
    }

    @Test
    fun `simplified export keeps both sides of a pause and the gap_movement point`() {
        val list = ArrayList<JSONObject>()
        // 10 min straight north, then 5 h standing (3 points), then the train gap point, then straight on.
        for (i in 0..120) list.add(timed(north(i * 50.0), lon0, i * 5L))
        list.add(timed(north(6000.0), lon0, 600L + 5 * 3600))
        list.add(timed(north(6000.0), lon0, 600L + 5 * 3600 + 30))
        list.add(timed(north(30_000.0), lon0, 600L + 5 * 3600 + 60 * 13, JSONObject().put("gap_movement", "vehicle")))
        for (i in 1..120) list.add(timed(north(30_000.0 + i * 50.0), lon0, 600L + 5 * 3600 + 60 * 13 + i * 5L))
        val out = TraceExport.thinFiltered(list, 10.0, 600_000L)
        assertTrue("kept ${out.size} of ${list.size}", out.size < 20)
        assertTrue(out.any { it.getJSONObject("properties").has("gap_movement") })
        // The last point before the 5 h pause (t = 600 s) and the first after it are both kept.
        assertTrue(out.any { it.getJSONObject("properties").getString("timestamp").endsWith("T00:10:00.000Z") || it.getJSONObject("properties").getString("timestamp").contains("T00:09:") })
        assertTrue(out.any { it.getJSONObject("properties").getString("timestamp").startsWith("2026-01-01T05:10:00") })
        assertEquals(list.first(), out.first())
        assertEquals(list.last(), out.last())
        // Tolerance 0 keeps everything.
        assertEquals(list.size, TraceExport.thinFiltered(list, 0.0, 600_000L).size)
    }

    @Test
    fun `written report is valid JSON and importable by existing readers`() {
        val head = JSONObject().put("app", JSONObject().put("name", "HopMap")).put("exportedAt", "2026-01-01T00:00:00.000Z")
        val filtered = (0..200).map { timed(north(it * 50.0), lon0, it * 5L) }
        val raw = (0..400).map { timed(north(it * 25.0), lon0, it * 2L) }
        val w = java.io.StringWriter()
        TraceExport.writeReport(w, head, listOf("traceFiltered" to TraceExport.thinFiltered(filtered, 10.0, 600_000L), "traceRaw" to raw))
        val back = JSONObject(w.toString())
        assertEquals("HopMap", back.getJSONObject("app").getString("name"))
        assertTrue(back.getJSONArray("traceFiltered").length() in 2..10)
        assertEquals(401, back.getJSONArray("traceRaw").length())
        val f0 = back.getJSONArray("traceRaw").getJSONObject(0)
        assertEquals("Feature", f0.getString("type"))
        assertTrue(f0.getJSONObject("properties").has("timestamp"))
        // Without any trace the object is still valid.
        val w2 = java.io.StringWriter()
        TraceExport.writeReport(w2, head, emptyList())
        assertEquals("HopMap", JSONObject(w2.toString()).getJSONObject("app").getString("name"))
    }

    @Test
    fun `three days of vehicle trace export under one megabyte by default`() {
        val rnd = java.util.Random(3)
        val list = ArrayList<JSONObject>()
        var lat = lat0; var lon = lon0; var h = 0.0
        for (day in 0 until 3) for (i in 0 until 806) {
            h += rnd.nextGaussian() * 5
            lat += Math.cos(Math.toRadians(h)) * 50 / 111_320.0
            lon += Math.sin(Math.toRadians(h)) * 50 / (111_320.0 * Math.cos(Math.toRadians(lat)))
            list.add(timed(lat - lat0 + lat0, lon, day * 3600L * 24 + i * 5L))
        }
        val w = java.io.StringWriter()
        TraceExport.writeReport(w, JSONObject().put("a", 1), listOf("traceFiltered" to TraceExport.thinFiltered(list, 10.0, 600_000L)))
        assertTrue("size ${w.toString().length}", w.toString().length < 1_000_000)
        // Not simplified it would be far bigger.
        val full = java.io.StringWriter()
        TraceExport.writeReport(full, JSONObject().put("a", 1), listOf("traceFiltered" to list))
        assertTrue(full.toString().length > w.toString().length)
    }

    // ---------------------------------------------------------------- F4-1 fast field scan

    @Test
    fun `fast scan reads what org json wrote`() {
        val f = timed(lat0, lon0, 5, JSONObject().put("sensor_timestamp", "2000-01-01T00:00:00.000Z").put("replaced_timestamp", "2001-01-01T00:00:00.000Z"))
        val text = f.toString()
        val p = TraceFields.position(text)!!
        assertEquals(lat0 + 0.987654321, p.lat, 1e-9)
        assertEquals(lon0 + 0.123456789, p.lon, 1e-9)
        assertEquals(8.725278, p.acc, 1e-6)
        assertEquals("2026-01-01T00:00:05.000Z", TraceFields.timestamp(text))
        val event = JSONObject().put("type", "Feature").put("geometry", JSONObject.NULL).put("properties", JSONObject().put("timestamp", "2026-01-01T00:00:00.000Z").put("event", "x")).toString()
        assertEquals(null, TraceFields.position(event))
        assertEquals("2026-01-01T00:00:00.000Z", TraceFields.timestamp(event))
        assertEquals(null, TraceFields.position("garbage"))
        // No accuracy: the same default as before (50 m).
        val noAcc = f.also { it.getJSONObject("properties").remove("accuracy_m") }.toString()
        assertEquals(50.0, TraceFields.position(noAcc)!!.acc, 0.0)
    }

    @Test
    fun `geometry from stored rows equals geometry from parsed features`() {
        val arr = JSONArray()
        for (i in 0 until 200) arr.put(timed(north(i * 20.0), lon0, i * 5L))
        val params = TraceGeometry.Params(10.0, 100, 50, 300.0)
        val a = TraceGeometry.compute(arr, params)!!
        val b = TraceGeometry.compute(TraceData.of(arr), params)!!
        assertEquals(a.lineJson, b.lineJson)
        assertEquals(a.segmentsJson, b.segmentsJson)
        assertEquals(a.pointCount, b.pointCount)
        assertNotNull(TraceData.of(arr).feature(3))
    }
}
