package io.github.vipemee.hopmap.sync

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F9-3: nothing but accepted, precise points leaves the phone, and never a "raw" key. */
class UploadEnvelopeTest {

    private fun pt(ts: String, acc: Double?, extra: (JSONObject) -> Unit = {}): JSONObject {
        val p = JSONObject().put("timestamp", ts)
        if (acc != null) p.put("accuracy_m", acc)
        extra(p)
        return JSONObject().put("type", "Feature")
            .put("geometry", JSONObject().put("type", "Point").put("coordinates", JSONArray(listOf(1.0, 2.0))))
            .put("properties", p)
    }

    private val trace = JSONArray()
        .put(pt("2026-12-11T08:00:00.000Z", 6.0))
        .put(pt("2026-12-11T08:00:05.000Z", 8000.0)) // coarse
        .put(pt("2026-12-11T08:00:10.000Z", 12.0) { it.put("rejected", "stale_cache") })
        .put(pt("2026-12-11T08:00:15.000Z", 30.0) { it.put("provisional", true) })
        .put(pt("2026-12-11T08:00:20.000Z", 5.0))
        .put(JSONObject().put("type", "Feature").put("geometry", JSONObject.NULL)
            .put("properties", JSONObject().put("timestamp", "2026-12-11T08:00:21.000Z").put("event", "movement_state")))

    @Test fun `filtered keeps only accepted precise points and events, sorted, one per timestamp`() {
        val out = UploadEnvelope.filtered(trace, pt("2026-12-11T08:00:20.000Z", 5.0), 100.0)
        val ts = (0 until out.length()).map { out.getJSONObject(it).getJSONObject("properties").getString("timestamp") }
        assertEquals(listOf("2026-12-11T08:00:00.000Z", "2026-12-11T08:00:20.000Z", "2026-12-11T08:00:21.000Z"), ts)
    }

    @Test fun `the envelope has no raw key anywhere`() {
        val env = UploadEnvelope.base(UploadEnvelope.filtered(trace, null, 100.0), "2026-12-11T09:00:00.000Z", "123")
        assertFalse(env.has("raw"))
        assertFalse(UploadEnvelope.containsRaw(env))
        assertEquals("hopmap-trace", env.getString("kind"))
        assertEquals(2, env.getInt("v"))
        // And not one rejected / coarse / provisional point inside it.
        val s = env.toString()
        assertFalse(s, s.contains("\"rejected\""))
        assertFalse(s, s.contains("\"provisional\""))
        assertFalse(s, s.contains("8000"))
    }

    @Test fun `containsRaw detects a raw key at any depth`() {
        assertTrue(UploadEnvelope.containsRaw(JSONObject().put("a", JSONObject().put("raw", JSONArray()))))
        assertTrue(UploadEnvelope.containsRaw(JSONObject().put("raw", 1)))
        assertFalse(UploadEnvelope.containsRaw(JSONObject().put("filtered", JSONArray())))
    }

    @Test fun `delta keeps only points after the covered timestamp and has no raw`() {
        val out = UploadEnvelope.filtered(trace, null, 100.0, afterTs = "2026-12-11T08:00:00.000Z")
        val d = UploadEnvelope.delta(out, "2026-12-11T09:00:00.000Z", "123", 4)
        assertEquals(2, d.getJSONArray("filtered").length())
        assertEquals(4L, d.getLong("seq"))
        assertEquals("123", d.getString("baseId"))
        assertFalse(UploadEnvelope.containsRaw(d))
    }

    @Test fun `a point without properties or timestamp is never uploaded`() {
        val t = JSONArray().put(JSONObject().put("geometry", JSONObject.NULL)).put(JSONObject().put("properties", JSONObject()))
        assertEquals(0, UploadEnvelope.filtered(t, null, 100.0).length())
    }
}
