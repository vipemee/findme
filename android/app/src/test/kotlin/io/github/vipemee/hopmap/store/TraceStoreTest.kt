package io.github.vipemee.hopmap.store

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure helpers of TraceStore (the SQLite/Keystore part is verified on device). */
class TraceStoreTest {

    @Test
    fun `timestamps parse as UTC and map to the right day bucket`() {
        val ms = TraceStore.parseTs("2026-12-07T23:59:59.999Z")!!
        assertEquals(1796687999999L, ms)
        assertEquals(20794L, TraceStore.dayOf(ms))
        assertEquals(20795L, TraceStore.dayOf(TraceStore.parseTs("2026-12-08T00:00:00.000Z")!!))
        assertEquals(0L, TraceStore.dayOf(0L))
        assertEquals(-1L, TraceStore.dayOf(-1L)) // floor, not truncation
    }

    private fun pt(ts: String?, id: Int) =
        JSONObject().put("id", id).put("properties", JSONObject().apply { if (ts != null) put("timestamp", ts) })

    @Test
    fun `F2-5 points are returned in time order, ties and untimed points keep their place`() {
        val list = listOf(
            pt("2026-12-10T06:00:10.000Z", 1),
            pt("2026-12-10T06:00:00.000Z", 2), // drained late
            pt(null, 3), // no timestamp: follows the point before it
            pt("2026-12-10T06:00:10.000Z", 4),
            pt("2026-12-10T06:00:20.000Z", 5),
        )
        assertEquals(listOf(2, 3, 1, 4, 5), TraceStore.sortedByTime(list).map { it.getInt("id") })
    }

    @Test
    fun `unparsable or missing timestamps give null`() {
        assertNull(TraceStore.parseTs(""))
        assertNull(TraceStore.parseTs("yesterday"))
        assertEquals("", TraceStore.timestampOf(JSONObject("{\"type\":\"Feature\"}")))
        assertEquals("2026-01-01T00:00:00.000Z", TraceStore.timestampOf(JSONObject("{\"properties\":{\"timestamp\":\"2026-01-01T00:00:00.000Z\"}}")))
    }
}
