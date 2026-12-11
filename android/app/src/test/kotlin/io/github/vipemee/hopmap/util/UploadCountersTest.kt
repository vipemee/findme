package io.github.vipemee.hopmap.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F9-7: daily upload counters by kind (synthetic clock). */
class UploadCountersTest {

    private var now = 1_000_000L
    private val lines = ArrayList<String>()
    private fun stats() = UsageStats({ now }, { lines += it }, 3_600_000L)

    @Test fun uploadsAreCountedByKindAndFlushedOncePerDay() {
        val s = stats()
        s.httpRequest("PUT:pos", 1400, 0)
        s.httpRequest("PUT:pos", 1400, 0)
        s.httpRequest("PUT:hist", 5000, 0)
        s.httpRequest("PUT:viewer", 90_000, 0)
        s.httpRequest("GET:dav", 0, 300) // not an upload
        s.uploadSlot()
        s.check(200, 100)
        val j = s.snapshotJson().getJSONObject("uploadsToday")
        assertEquals(2L, j.getJSONObject("position").getLong("requests"))
        assertEquals(2800L, j.getJSONObject("position").getLong("bytesOut"))
        assertEquals(5000L, j.getJSONObject("history").getLong("bytesOut"))
        assertEquals(90_000L, j.getJSONObject("viewer_copy").getLong("bytesOut"))
        assertEquals(1, j.getInt("slotsWithUpload"))
        assertEquals(1L, j.getLong("checks"))
        assertEquals(300L, j.getLong("checkBytes"))
        now += 86_400_000L + 1
        s.alarmWake() // the first event after the day flushes the daily line
        val daily = lines.single { it.startsWith("daily upload counters") }
        assertTrue(daily, daily.contains("uploads=4 slots_with_upload=1 bytes_out=97800B"))
        assertTrue(daily, daily.contains("position:2/2800B") && daily.contains("history:1/5000B") && daily.contains("viewer_copy:1/90000B"))
        assertTrue(daily, daily.contains("checks=1 check_bytes=300B"))
        // The new day starts at zero.
        assertEquals(0, s.snapshotJson().getJSONObject("uploadsToday").getInt("slotsWithUpload"))
    }

    @Test fun viewerDeltaPathsCountAsViewerCopy() {
        assertEquals("PUT:viewer", UsageStats.httpKind("PUT", "/remote.php/dav/files/u/HopMap/solo/m/viewer-delta/1-000000.sealed"))
        assertEquals("PUT:hist", UsageStats.httpKind("PUT", "/remote.php/dav/files/u/HopMap/solo/m/hist/2026-12-11/0735-0.bin"))
        assertEquals("PUT:pos", UsageStats.httpKind("PUT", "/remote.php/dav/files/u/HopMap/solo/m/pos.bin"))
    }
}
