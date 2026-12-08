package io.github.vipemee.hopmap.util

import io.github.vipemee.hopmap.mls.GroupRepository
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A1-12: payload sizes fall into buckets; login hashes are salted per group. */
class PaddingTest {

    private fun size(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun `padded payloads land on bucket multiples and keep their content`() {
        val small = """{"type":"Feature","properties":{"ts":"2026-12-08T10:00:00Z"},"geometry":{"type":"Point","coordinates":[2.35,48.85]}}"""
        val big = """{"type":"Feature","properties":{"ts":"2026-12-08T10:00:00Z","acc":4.2,"speed":1.3,"bearing":270,"provider":"gps","é":"ü"},"geometry":{"type":"Point","coordinates":[2.351234,48.851234]}}"""
        val a = Padding.padJson(small, 512)
        val b = Padding.padJson(big, 512)
        assertEquals(0, size(a) % 512)
        assertEquals(size(a), size(b)) // both fit one bucket: indistinguishable by size
        val o = JSONObject(b)
        assertEquals(2.351234, o.getJSONObject("geometry").getJSONArray("coordinates").getDouble(0), 0.0)
        // Re-padding is stable (the old _pad is replaced, not added to).
        assertEquals(size(a), size(Padding.padJson(a, 512)))
    }

    @Test
    fun `bucket 0 or non-object input leaves the text unchanged`() {
        assertEquals("{\"a\":1}", Padding.padJson("{\"a\":1}", 0))
        assertEquals("[1,2]", Padding.padJson("[1,2]", 512))
    }

    @Test
    fun `member hashes differ per group and ignore case`() {
        val g1 = "0123456789abcdef0123456789abcdef"
        val g2 = "fedcba9876543210fedcba9876543210"
        assertEquals(GroupRepository.memberHash(g1, "Alice"), GroupRepository.memberHash(g1, " alice "))
        assertNotEquals(GroupRepository.memberHash(g1, "alice"), GroupRepository.memberHash(g2, "alice"))
        assertTrue(Regex("[0-9a-f]{64}").matches(GroupRepository.memberHash(g1, "alice")))
    }
}
