package io.github.vipemee.hopmap.trace

import io.github.vipemee.hopmap.location.PositionFilter
import org.json.JSONArray
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Geometry of the "My trace" screen, computed off the main thread (pure: no map, no UI).
 *
 * F4-2: the whole trace is drawn as a SIMPLIFIED line (Douglas-Peucker, tolerance in metres, with a
 * cap on the number of points) when zoomed out; the full detail line is only a second source shown
 * when zoomed in. The heat segments (density per cell) are computed on the simplified cluster points.
 * Every threshold is a user setting passed in [Params] (AGENTS.md rule).
 */
object TraceGeometry {

    /** A position of the trace: [acc] is the accuracy radius in metres. */
    class P(val lat: Double, val lon: Double, val acc: Double)

    class Params(
        /** Douglas-Peucker tolerance (m) of the line drawn when zoomed out. */
        val toleranceM: Double,
        /** Most points kept in the simplified line (the tolerance grows until it fits). */
        val maxPoints: Int,
        /** Most points (the newest) of the detail line shown when zoomed in. */
        val detailMaxPoints: Int,
        /** Minimum visible width (m) of the initial camera. */
        val minWidthM: Double,
    )

    class Result(
        /** Heat segments (FeatureCollection, property "a" = opacity 0..1). */
        val segmentsJson: String,
        /** Simplified line over the whole trace (LineString feature or empty collection). */
        val lineJson: String,
        /** Detail line of the newest points (shown when zoomed in). */
        val detailJson: String,
        val cLat: Double,
        val cLon: Double,
        val latHalf: Double,
        val lonHalf: Double,
        val firstLat: Double,
        val firstLon: Double,
        /** Positions of the trace. */
        val pointCount: Int,
        /** Points of the simplified line. */
        val lineCount: Int,
        /** Heat segments. */
        val segmentCount: Int,
    )

    /** Positions of a GeoJSON feature array in order; events (null geometry) are skipped. */
    fun extract(points: JSONArray): List<P> {
        val out = ArrayList<P>(points.length())
        for (i in 0 until points.length()) {
            val f = points.optJSONObject(i) ?: continue
            if (f.isNull("geometry")) continue // trace event (wake-up, movement change...), not a position
            val c = f.getJSONObject("geometry").getJSONArray("coordinates")
            val acc = f.optJSONObject("properties")?.optDouble("accuracy_m", Double.NaN)?.takeIf { !it.isNaN() } ?: 50.0
            out.add(P(c.getDouble(1), c.getDouble(0), acc))
        }
        return out
    }

    /** Douglas-Peucker on a local planar projection; first and last points are always kept. Iterative (no recursion depth issue). */
    fun simplify(pts: List<P>, toleranceM: Double): List<P> {
        val n = pts.size
        if (n <= 2 || toleranceM <= 0.0) return pts
        val lat0 = pts[0].lat
        val kx = 111_320.0 * cos(Math.toRadians(lat0))
        val ky = 110_540.0
        val x = DoubleArray(n) { pts[it].lon * kx }
        val y = DoubleArray(n) { pts[it].lat * ky }
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(0, n - 1))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            if (b <= a + 1) continue
            var maxD = -1.0
            var idx = -1
            val dx = x[b] - x[a]
            val dy = y[b] - y[a]
            val len = hypot(dx, dy)
            for (i in a + 1 until b) {
                val d = if (len == 0.0) hypot(x[i] - x[a], y[i] - y[a])
                else abs(dy * (x[i] - x[a]) - dx * (y[i] - y[a])) / len
                if (d > maxD) { maxD = d; idx = i }
            }
            if (maxD > toleranceM && idx > 0) {
                keep[idx] = true
                stack.addLast(intArrayOf(a, idx))
                stack.addLast(intArrayOf(idx, b))
            }
        }
        val out = ArrayList<P>()
        for (i in 0 until n) if (keep[i]) out.add(pts[i])
        return out
    }

    /** [simplify] with a growing tolerance until at most [maxPoints] remain. */
    fun simplifyCapped(pts: List<P>, toleranceM: Double, maxPoints: Int): List<P> {
        var tol = max(toleranceM, 0.0)
        var out = simplify(pts, tol)
        var guard = 0
        while (out.size > max(maxPoints, 2) && guard++ < 24) {
            tol = if (tol <= 0.0) 1.0 else tol * 1.6
            out = simplify(pts, tol)
        }
        return out
    }

    /** Cluster of adjacent points within the accuracy circle -> first + last (static stops do not skew the heat). */
    fun clusterStops(pts: List<P>): List<P> {
        if (pts.isEmpty()) return pts
        val filtered = ArrayList<P>()
        var first = pts[0]
        var last = pts[0]
        for (i in 1 until pts.size) {
            val p = pts[i]
            val acc = maxOf(first.acc, p.acc, 20.0)
            if (PositionFilter.distanceM(first.lat, first.lon, p.lat, p.lon) <= acc) {
                last = p
            } else {
                filtered.add(first)
                if (last !== first) filtered.add(last)
                first = p
                last = p
            }
        }
        filtered.add(first)
        if (last !== first) filtered.add(last)
        return filtered
    }

    private const val CELL = 0.005 // ~500 m

    private fun rasterize(a: P, b: P): List<Long> {
        val out = LinkedHashSet<Long>()
        val d = PositionFilter.distanceM(a.lat, a.lon, b.lat, b.lon)
        val steps = max(1, (d / (CELL * 111000.0) * 2).toInt())
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            val lat = a.lat + (b.lat - a.lat) * t
            val lon = a.lon + (b.lon - a.lon) * t
            out.add(((lat / CELL).toInt().toLong() shl 32) xor ((lon / CELL).toInt().toLong() and 0xffffffffL))
        }
        return out.toList()
    }

    /** Appends `[lon,lat]` with 6 decimals (about 0.1 m) without String.format (slow on a phone). */
    private fun appendCoord(sb: StringBuilder, p: P) {
        sb.append('['); appendFixed6(sb, p.lon); sb.append(','); appendFixed6(sb, p.lat); sb.append(']')
    }

    private fun appendFixed6(sb: StringBuilder, v: Double) {
        var n = Math.round(v * 1_000_000.0)
        if (n < 0) { sb.append('-'); n = -n }
        sb.append(n / 1_000_000)
        sb.append('.')
        val s = (n % 1_000_000).toInt().toString()
        for (i in s.length until 6) sb.append('0')
        sb.append(s)
    }

    private fun lineJson(pts: List<P>): String =
        if (pts.size > 1) {
            val sb = StringBuilder(pts.size * 24 + 100)
            sb.append("""{"type":"Feature","properties":{},"geometry":{"type":"LineString","coordinates":[""")
            for (i in pts.indices) { if (i > 0) sb.append(','); appendCoord(sb, pts[i]) }
            sb.append("]}}").toString()
        } else {
            EMPTY
        }

    const val EMPTY = """{"type":"FeatureCollection","features":[]}"""

    /** Everything the screen draws. Null when there is no position. */
    fun compute(points: JSONArray, p: Params): Result? = compute(extract(points), p)

    /** Same, from the stored JSON text of the features (no JSON parse; events are skipped). */
    fun compute(data: TraceData, p: Params): Result? {
        val pts = arrayOfNulls<P>(data.rows.size)
        java.util.stream.IntStream.range(0, pts.size).parallel().forEach { i -> pts[i] = TraceFields.position(data.rows[i]) }
        return compute(pts.filterNotNull(), p)
    }

    fun compute(pts: List<P>, p: Params): Result? {
        if (pts.isEmpty()) return null
        // Heat: cluster the stops, simplify, then density per ~500 m cell.
        val heatPts = simplify(clusterStops(pts), p.toleranceM)
        val cellCount = HashMap<Long, Int>()
        val segCells = ArrayList<List<Long>>()
        for (i in 0 until heatPts.size - 1) {
            val cells = rasterize(heatPts[i], heatPts[i + 1])
            segCells.add(cells)
            for (c in cells) cellCount[c] = (cellCount[c] ?: 0) + 1
        }
        val maxCount = cellCount.values.maxOrNull()?.coerceAtLeast(1) ?: 1
        val seg = StringBuilder("""{"type":"FeatureCollection","features":[""")
        for (i in segCells.indices) {
            val segMax = segCells[i].maxOfOrNull { cellCount[it] ?: 0 } ?: 0
            val t = segMax.toDouble() / maxCount
            val a = (50 + 205 * t).coerceIn(50.0, 255.0) / 255.0 // 50 semi-transparent -> 255 opaque
            if (i > 0) seg.append(',')
            seg.append("""{"type":"Feature","properties":{"a":""").append(Math.round(a * 1000) / 1000.0)
                .append("""},"geometry":{"type":"LineString","coordinates":[""")
            appendCoord(seg, heatPts[i]); seg.append(','); appendCoord(seg, heatPts[i + 1]); seg.append("]}}")
        }
        seg.append("]}")

        val simple = simplifyCapped(pts, p.toleranceM, p.maxPoints)
        val detail = if (pts.size > p.detailMaxPoints) pts.subList(pts.size - max(p.detailMaxPoints, 2), pts.size) else pts

        var minLat = Double.MAX_VALUE; var maxLat = -Double.MAX_VALUE
        var minLon = Double.MAX_VALUE; var maxLon = -Double.MAX_VALUE
        for (q in pts) {
            minLat = min(minLat, q.lat); maxLat = max(maxLat, q.lat)
            minLon = min(minLon, q.lon); maxLon = max(maxLon, q.lon)
        }
        val cLat = (minLat + maxLat) / 2
        val cLon = (minLon + maxLon) / 2
        val minSpanDeg = p.minWidthM / 111320.0
        val latHalf = max((maxLat - minLat) / 2, minSpanDeg / 2)
        val lonHalf = max((maxLon - minLon) / 2, minSpanDeg / 2 / cos(Math.toRadians(cLat)).coerceAtLeast(0.01))
        val first = heatPts.firstOrNull() ?: pts[0]
        return Result(
            seg.toString(), lineJson(simple), lineJson(detail), cLat, cLon, latHalf, lonHalf, first.lat, first.lon,
            pts.size, simple.size, segCells.size,
        )
    }
}
