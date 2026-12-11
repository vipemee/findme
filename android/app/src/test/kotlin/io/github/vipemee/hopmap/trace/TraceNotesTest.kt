package io.github.vipemee.hopmap.trace

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** F5-2: "stayed here" and the gap reason of a trace point (synthetic times). */
class TraceNotesTest {

    private fun props(ts: String, replaced: String? = null, reason: String? = null) = JSONObject().apply {
        put("timestamp", ts)
        if (replaced != null) put("replaced_timestamp", replaced)
        if (reason != null) put("gap_reason", reason)
    }

    @Test fun aReplacedPointShowsTheStayFromItsFirstToItsLastConfirmation() {
        val s = TraceNotes.stay(props("2026-01-01T22:30:03.000Z", "2026-01-02T03:03:52.000Z"), 600_000L)
        assertNotNull(s)
        assertEquals((4 * 60 + 33) * 60_000L + 49_000L, s!!.untilMs - s.fromMs)
    }

    @Test fun aShortStayOrAPointWithoutReplacementShowsNothing() {
        assertNull(TraceNotes.stay(props("2026-01-01T22:30:03.000Z", "2026-01-01T22:35:03.000Z"), 600_000L))
        assertNull(TraceNotes.stay(props("2026-01-01T22:30:03.000Z"), 600_000L))
        assertNull(TraceNotes.stay(null, 600_000L))
    }

    @Test fun theGapReasonIsReadBackAndNamed() {
        assertEquals("timer_late", TraceNotes.gapReason(props("2026-01-01T22:30:03.000Z", reason = "timer_late")))
        assertNull(TraceNotes.gapReason(props("2026-01-01T22:30:03.000Z")))
        assertEquals("gap_reason_alarm_late", TraceNotes.gapReasonKey("alarm_late"))
    }
}
