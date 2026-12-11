package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** F9-2 layout 2 and A0-9 (layout 1) against an in-memory WebDAV. No coordinates, no real names. */
class HistLayoutTest {

    private val creds = DavCredentials.Account("user", "secret")
    private val t0 = 1_797_000_000_000L // 2026-12-11 UTC

    private fun points(f: FakeDav, rel: String): List<String> {
        val arr = JSONObject(String(f.files[f.path(rel)]!!)).getJSONArray("points")
        return (0 until arr.length()).map { arr.getString(it) }
    }

    // ---- layout 2 -------------------------------------------------------------------------

    @Test fun layout2WritesOneSmallCreateOnlyFilePerBatchAndNeverReadsOrRewrites() {
        val f = FakeDav()
        val dav = WebDavClient(f.client())
        val a = putHistBatch(dav, f.url("hist"), creds, listOf("p1", "p2"), t0, "T")
        val b = putHistBatch(dav, f.url("hist"), creds, listOf("p3"), t0 + 5_000, "T") // same minute
        assertTrue(a, Regex("\\d{4}-\\d{2}-\\d{2}/\\d{4}-0\\.bin").matches(a))
        assertEquals(a.replace("-0.bin", "-1.bin"), b)
        assertEquals(listOf("p1", "p2"), points(f, "hist/$a"))
        assertEquals(listOf("p3"), points(f, "hist/$b"))
        assertEquals("no GET at all: no read-modify-write", 0, f.count("GET"))
        assertTrue(f.requests.none { it.startsWith("PUT") && it.endsWith("-> 204") }) // nothing was overwritten
    }

    @Test fun aTakenNameMovesToTheNextCounterAndAMissingDayFolderIsCreatedOnce() {
        val f = FakeDav()
        val dav = WebDavClient(f.client())
        val first = putHistBatch(dav, f.url("hist"), creds, listOf("x"), t0, "T")
        assertTrue(f.folders.any { it.endsWith("/hist/" + first.substringBefore('/')) })
        val orig = String(f.files[f.path("hist/$first")]!!)
        val second = putHistBatch(dav, f.url("hist"), creds, listOf("y"), t0, "T") // 412 on -0, then -1
        assertTrue(second.endsWith("-1.bin"))
        assertEquals("the first file is untouched", orig, String(f.files[f.path("hist/$first")]!!))
        assertEquals(1, f.requests.count { it.startsWith("MKCOL") })
    }

    @Test fun readersListBothLayoutsOfTheSameDay() {
        val f = FakeDav()
        val dav = WebDavClient(f.client())
        f.put("hist/2026-12-10.bin", """{"v":1,"points":["a","b"]}""") // legacy day file
        f.put("hist/2026-12-01.bin", """{"v":1,"points":["old"]}""")
        f.folders += f.path("hist/2026-12-11"); f.folders += f.path("hist/2026-12-10")
        f.put("hist/2026-12-11/0735-0.bin", """{"v":1,"points":["c"]}""")
        f.put("hist/2026-12-11/0740-0.bin", """{"v":1,"points":["d","e"]}""")
        f.put("hist/2026-12-10/2359-0.bin", """{"v":1,"points":["b2"]}""") // same day as the legacy file
        f.put("hist/notes.txt", "ignore me")
        val all = listHistFiles(dav, f.url("hist"), creds, 0L).map { it.substringAfter("/hist/") }.toSet()
        assertEquals(setOf("2026-12-10.bin", "2026-12-01.bin", "2026-12-11/0735-0.bin", "2026-12-11/0740-0.bin", "2026-12-10/2359-0.bin"), all)
        // A cutoff drops whole days before it, in both layouts.
        val cutoff = 1_796_860_800_000L // 2026-12-10 00:00 UTC
        val recent = listHistFiles(dav, f.url("hist"), creds, cutoff).map { it.substringAfter("/hist/") }.toSet()
        assertEquals(setOf("2026-12-10.bin", "2026-12-11/0735-0.bin", "2026-12-11/0740-0.bin", "2026-12-10/2359-0.bin"), recent)
        // Union of the blobs (timestamp dedupe happens after decryption, in the reader).
        val blobs = recent.flatMap { rel -> points(f, "hist/$rel") }.toSet()
        assertEquals(setOf("a", "b", "b2", "c", "d", "e"), blobs)
    }

    @Test fun aListingErrorIsAnErrorAndNeverReadsAsEmpty() {
        val f = FakeDav()
        f.folders.remove(f.path("hist")) // PROPFIND answers 404
        try {
            listHistFiles(WebDavClient(f.client()), f.url("hist"), creds, 0L)
            fail("must throw")
        } catch (e: java.io.IOException) { /* expected */ }
    }

    @Test fun dayNamesOfBothLayoutsParseAnythingElseIsIgnored() {
        assertNotNull(histDayOf("2026-12-11.bin"))
        assertEquals(histDayOf("2026-12-11.bin"), histDayOf("2026-12-11"))
        assertNull(histDayOf("hist"))
        assertNull(histDayOf("notes.txt"))
    }

    // ---- A0-9, layout 1 -------------------------------------------------------------------

    private val day = "hist/2026-12-11.bin"

    @Test fun a09AGetErrorNeverOverwritesTheDayFile() {
        val f = FakeDav()
        f.put(day, """{"v":1,"points":["a","b","c"]}""")
        f.forceGet = { 500 }
        try {
            appendHistPoints(WebDavClient(f.client()), f.url(day), creds, listOf("new"), "T", 3)
            fail("must throw")
        } catch (e: java.io.IOException) { /* expected */ }
        assertEquals(0, f.count("PUT"))
        assertEquals(listOf("a", "b", "c"), points(f, day))
    }

    @Test fun a09AnUnreadableBodyNeverOverwritesEither() {
        val f = FakeDav()
        f.put(day, "<html>proxy error</html>")
        try {
            appendHistPoints(WebDavClient(f.client()), f.url(day), creds, listOf("new"), "T", 2)
            fail("must throw")
        } catch (e: Exception) { /* expected */ }
        assertEquals(0, f.count("PUT"))
        assertEquals("<html>proxy error</html>", String(f.files[f.path(day)]!!))
    }

    @Test fun a09OnlyARealNotFoundMeansEmptyAndTheFileIsCreatedIfAbsent() {
        val f = FakeDav()
        appendHistPoints(WebDavClient(f.client()), f.url(day), creds, listOf("a"), "T", 3)
        assertEquals(listOf("a"), points(f, day))
        assertTrue(f.requests.any { it.startsWith("PUT") && it.endsWith("-> 201") })
    }

    @Test fun a09AConcurrentWriterCausesA412AReReadAndNoLostUpdate() {
        val f = FakeDav()
        f.put(day, """{"v":1,"points":["a"]}""")
        // Another device appends "z" between our GET and our PUT.
        f.beforePut = { f.put(day, """{"v":1,"points":["a","z"]}""") }
        appendHistPoints(WebDavClient(f.client()), f.url(day), creds, listOf("n"), "T", 3)
        assertEquals(listOf("a", "z", "n"), points(f, day))
        assertTrue(f.requests.any { it.endsWith("-> 412") })
    }
}
