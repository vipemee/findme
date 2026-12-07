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

    @Test
    fun `unparsable or missing timestamps give null`() {
        assertNull(TraceStore.parseTs(""))
        assertNull(TraceStore.parseTs("yesterday"))
        assertEquals("", TraceStore.timestampOf(JSONObject("{\"type\":\"Feature\"}")))
        assertEquals("2026-01-01T00:00:00.000Z", TraceStore.timestampOf(JSONObject("{\"properties\":{\"timestamp\":\"2026-01-01T00:00:00.000Z\"}}")))
    }
}
