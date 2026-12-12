package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.sync.StatusSentence.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F10-6: synthetic histories (no coordinates except one made-up fix) for the status and its sentences. */
class StatusReportTest {

    private val min = 60_000L
    private val t0 = 1_797_000_000_000L // "22:30"

    private fun status(
        at: Long, state: String = "still", declared: Long = 30 * min, reason: String = StatusReport.STILL,
        gasp: String? = null, since: Long = t0, reasonSince: Long = t0, battery: Int? = null, fix: StatusReport.Fix? = null,
        watch: StatusReport.Watch? = null, mode: String = StatusReport.NORMAL,
    ) = StatusReport.Status(
        seq = 1, at = at, app = "x", state = state, stillSince = if (state == "still") since else 0L, lastFixAt = at - min, lastFixAccM = 6.0,
        declaredMs = declared, nextNewsBy = StatusReport.nextNewsBy(at, declared, 75, 2 * min), mode = mode, reason = reason,
        reasonSince = reasonSince, gasp = gasp, watch = watch, fix = fix, battery = battery?.let { StatusReport.Battery(it, false) },
    )

    @Test fun nextNewsByAddsTheSlackThePlatformMayAdd() {
        assertEquals(t0 + 30 * min + 22 * min + 30_000L, StatusReport.nextNewsBy(t0, 30 * min, 75, 2 * min))
        assertEquals(t0 + 5 * min + 3 * min + 45_000L, StatusReport.nextNewsBy(t0, 5 * min, 75, 2 * min))
        assertEquals("the minimum slack applies to a short promise", t0 + min + 2 * min, StatusReport.nextNewsBy(t0, min, 75, 2 * min))
    }

    @Test fun jsonRoundTripKeepsTheFieldsAndIgnoresNewerVersions() {
        val s = status(t0 + 100 * min, fix = StatusReport.Fix(t0, 1.5, 2.5, 5.0), watch = StatusReport.Watch("r1", "active", t0 + 600_000L, t0 + 1000L), battery = 41)
        val back = StatusReport.fromJson(StatusReport.toJson(s))!!
        assertEquals(s.at, back.at); assertEquals("still", back.state); assertEquals("r1", back.watch!!.req)
        assertEquals(41, back.battery!!.pct); assertEquals(2.5, back.fix!!.lon, 0.0)
        assertNull(StatusReport.fromJson("""{"v":2,"kind":"status","seq":1,"at":1,"state":"still","declaredMs":1,"nextNewsBy":2,"mode":"normal","reason":"none"}"""))
        assertEquals("padded to a multiple of 256 bytes", 0, StatusReport.toJson(s).toByteArray().size % 256)
        assertFalse("no fix and no battery unless asked", StatusReport.toJson(status(t0)).contains("\"fix\""))
        assertFalse(StatusReport.toJson(status(t0)).contains("battery"))
    }

    @Test fun theReasonFollowsThePriorityOrder() {
        fun r(i: StatusReport.ReasonInput) = StatusReport.reasonOf(i)
        assertEquals("none", r(StatusReport.ReasonInput()))
        assertEquals("still", r(StatusReport.ReasonInput(still = true)))
        assertEquals("night_quiet", r(StatusReport.ReasonInput(still = true, nightMode = true)))
        assertEquals("no_network", r(StatusReport.ReasonInput(still = true, noNetwork = true)))
        assertEquals("location_off", r(StatusReport.ReasonInput(locationOff = true, batterySaver = true, still = true)))
        assertEquals("permission_missing", r(StatusReport.ReasonInput(permissionMissing = true, locationOff = true)))
        assertEquals("last_gasp", r(StatusReport.ReasonInput(lastGasp = true, permissionMissing = true)))
    }

    @Test fun aStillPhoneWritesOnceThenStaysQuietUntilThePromiseRunsOut() {
        val a = status(t0)
        assertTrue("first status", StatusReport.needsWrite(null, a, t0))
        assertFalse(StatusReport.needsWrite(a, status(t0 + 10 * min), t0 + 10 * min))
        assertFalse(StatusReport.needsWrite(a, status(t0 + 29 * min), t0 + 29 * min))
        assertTrue("heartbeat due", StatusReport.needsWrite(a, status(t0 + 30 * min), t0 + 30 * min))
        assertTrue("state change", StatusReport.needsWrite(a, status(t0 + 5 * min, state = "walking", reason = "none"), t0 + 5 * min))
        assertTrue("reason change", StatusReport.needsWrite(a, status(t0 + 5 * min, reason = "location_off"), t0 + 5 * min))
        val fix = StatusReport.Fix(t0, 1.0, 2.0, 5.0)
        assertTrue("a watch answer always carries its fix", StatusReport.needsWrite(a, status(t0 + min, fix = fix), t0 + min))
    }

    // ---- sentences ------------------------------------------------------------------------

    @Test fun stillOvernightAsDeclaredIsProbablyHereNotStale() {
        val s = status(t0 + 6 * 60 * min, declared = 30 * min) // checked at "04:30"
        val sent = StatusSentence.compose(s, t0 + 6 * 60 * min + 40 * min) // read 40 minutes later: inside the slack
        assertEquals("status_still", sent.key)
        assertEquals(Kind.ANNOUNCED, sent.kind)
        assertEquals(3, sent.args.size)
    }

    @Test fun silenceBeyondThePromiseOfAMovingPhoneIsOverdueAndNeverAPosition() {
        val s = status(t0, state = "vehicle", declared = 5 * min, reason = StatusReport.NONE)
        assertEquals("status_moving", StatusSentence.compose(s, t0 + 2 * min).key)
        val late = StatusSentence.compose(s, t0 + 30 * min)
        assertEquals("status_overdue", late.key)
        assertEquals(Kind.OVERDUE, late.kind)
        assertEquals("vehicle", (late.args[2] as StatusSentence.Arg.Text).s)
    }

    @Test fun anOverdueStillPhoneSaysLastKnownStillAtThisPlace() {
        val s = status(t0, declared = 30 * min)
        assertEquals("status_overdue_still", StatusSentence.compose(s, t0 + 5 * 60 * min).key)
    }

    @Test fun locationSwitchedOffIsAReportedProblemEvenWhenOverdue() {
        val s = status(t0, state = "walking", reason = StatusReport.LOCATION_OFF, reasonSince = t0 - 10 * min)
        val sent = StatusSentence.compose(s, t0 + 3 * 60 * min)
        assertEquals("status_location_off", sent.key)
        assertEquals(Kind.PROBLEM, sent.kind)
        assertEquals(t0 - 10 * min, (sent.args[0] as StatusSentence.Arg.Time).ms)
    }

    @Test fun aBatteryDeathIsALastGaspThenSilenceStaysTheLastGasp() {
        val s = status(t0, state = "walking", reason = StatusReport.LAST_GASP, gasp = "battery_low", battery = 4)
        for (later in listOf(1L, 60L, 600L)) {
            val sent = StatusSentence.compose(s, t0 + later * min)
            assertEquals("status_last_gasp_battery_low", sent.key)
            assertEquals(4L, (sent.args[1] as StatusSentence.Arg.Num).n)
            assertEquals(Kind.PROBLEM, sent.kind)
        }
        assertEquals("status_last_gasp_shutdown", StatusSentence.compose(status(t0, reason = StatusReport.LAST_GASP, gasp = "shutdown"), t0).key)
    }

    @Test fun aPhoneWithoutStatusFallsBackToLastSeen() {
        assertEquals("status_unknown_old_phone", StatusSentence.unknownOldPhone(t0).key)
    }

    @Test fun theOwnScreenSaysProbablyHereStillSinceWithTheNextCheck() {
        val s = status(t0 + 60 * min)
        val sent = StatusSentence.compose(s, t0 + 60 * min, own = true, nextCheckMs = t0 + 75 * min)
        assertEquals("status_own_still", sent.key)
        assertEquals(15L, (sent.args[1] as StatusSentence.Arg.Num).n)
        val moving = StatusSentence.compose(status(t0, state = "walking", reason = StatusReport.NONE), t0, own = true, nextCheckMs = t0 + 20_000L)
        assertEquals("status_own_moving", moving.key)
        assertNotNull(moving)
    }
}
