package io.github.vipemee.hopmap.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** F1-3: hourly counters (synthetic clock, no Android). */
class UsageStatsTest {

    private var now = 1_000_000L
    private val lines = ArrayList<String>()
    private fun stats() = UsageStats({ now }, { lines += it }, 3_600_000L)

    @Test
    fun `nothing is written before the interval elapses`() {
        val s = stats()
        s.locationCycle("fresh")
        now += 3_599_000L
        s.alarmWake()
        assertTrue(lines.isEmpty())
    }

    @Test
    fun `an event after the interval flushes one line and resets`() {
        val s = stats()
        s.locationCycle("fresh")
        s.locationCycle("continuous")
        s.gnssWindow(90_000L)
        s.httpRequest("PUT:pos", 1400, 0)
        s.httpRequest("PROPFIND:dav", 200, 3000)
        s.alarmWake()
        now += 3_600_000L
        s.alarmWake() // triggers the flush; this wake belongs to the NEW window
        assertEquals(1, lines.size)
        val l = lines[0]
        assertTrue(l, l.contains("location_cycles=2 (fresh=1 continuous=1)"))
        assertTrue(l, l.contains("gnss_on_min=1.5"))
        assertTrue(l, l.contains("alarm_wakes=1"))
        assertTrue(l, l.contains("http=2 out=1600B in=3000B"))
        assertTrue(l, l.contains("PUT:pos:1"))
        assertTrue(l.length < 400)
        now += 3_600_000L
        s.flush()
        assertTrue(lines[1], lines[1].contains("alarm_wakes=1"))
        assertTrue(lines[1], lines[1].contains("location_cycles=0"))
    }

    @Test
    fun `continuous GNSS and movement states accrue minutes`() {
        val s = stats()
        s.movementState("walking")
        now += 10 * 60_000L
        s.movementState("vehicle")
        s.continuousGnss(true)
        now += 30 * 60_000L
        s.continuousGnss(false)
        s.movementState("stopped")
        now += 20 * 60_000L
        s.flush()
        val l = lines[0]
        assertTrue(l, l.contains("gnss_on_min=30.0"))
        assertTrue(l, l.contains("walking:10.0"))
        assertTrue(l, l.contains("vehicle:30.0"))
        assertTrue(l, l.contains("stopped:20.0"))
    }

    @Test
    fun `GNSS still on at flush time counts up to the flush and keeps counting`() {
        val s = stats()
        s.continuousGnss(true)
        now += 60 * 60_000L
        s.flush()
        assertTrue(lines[0], lines[0].contains("gnss_on_min=60.0"))
        now += 30 * 60_000L
        s.flush()
        assertTrue(lines[1], lines[1].contains("gnss_on_min=30.0"))
    }

    @Test
    fun `http kind has no account or url part`() {
        assertEquals("PUT:pos", UsageStats.httpKind("PUT", "/remote.php/dav/files/alice/HopMap/solo/x/pos/a.bin"))
        assertEquals("GET:hist", UsageStats.httpKind("GET", "/remote.php/dav/files/alice/HopMap/solo/x/hist/2026-12-11.bin"))
        assertEquals("POST:ocs", UsageStats.httpKind("POST", "/ocs/v2.php/apps/files_sharing/api/v1/shares"))
        assertEquals("PROPFIND:dav", UsageStats.httpKind("PROPFIND", "/remote.php/dav/files/alice/"))
    }
}
