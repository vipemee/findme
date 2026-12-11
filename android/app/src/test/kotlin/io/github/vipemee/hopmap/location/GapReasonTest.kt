package io.github.vipemee.hopmap.location

import io.github.vipemee.hopmap.location.GapReason.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F5-2: the reason code of a recording gap. Synthetic numbers only. */
class GapReasonTest {

    private val min = 60_000L

    private fun input(
        gap: Long, expected: Long = 20 * min, trigger: Trigger = Trigger.SERVICE_LOOP, late: Long = 0L,
        restarted: Boolean = false, skip: String? = null,
    ) = GapReason.Input(gap, expected, 2.0f, trigger, late, 120_000L, restarted, skip)

    @Test fun aCycleOnTimeIsNotAGap() {
        assertNull(GapReason.classify(input(gap = 22 * min)))
        assertNull(GapReason.classify(input(gap = 40 * min))) // exactly factor x expected is still fine
        assertFalse(GapReason.isGap(input(gap = 0)))
    }

    @Test fun theOwnersNight273MinutesWithA20MinuteSettingIsAGapOnTheServiceTimer() {
        val i = input(gap = 273 * min, expected = 20 * min)
        assertTrue(GapReason.isGap(i))
        assertEquals(GapReason.TIMER_LATE, GapReason.classify(i))
    }

    @Test fun anAlarmThatTookOverBecauseTheServiceWaitDidNotEndIsNamed() {
        assertEquals(GapReason.SERVICE_OVERDUE, GapReason.classify(input(gap = 90 * min, trigger = Trigger.ALARM_SERVICE_OVERDUE)))
    }

    @Test fun aLateAlarmIsNamedOnlyAboveTheThreshold() {
        assertEquals(GapReason.ALARM_LATE, GapReason.classify(input(gap = 90 * min, trigger = Trigger.ALARM, late = 30 * min)))
        assertEquals(GapReason.UNKNOWN, GapReason.classify(input(gap = 90 * min, trigger = Trigger.ALARM, late = 10_000L)))
    }

    @Test fun aRestartWinsOverEverythingElse() {
        assertEquals(
            GapReason.PROCESS_RESTARTED,
            GapReason.classify(input(gap = 90 * min, trigger = Trigger.ALARM, late = 30 * min, restarted = true, skip = GapReason.LOCATION_OFF)),
        )
    }

    @Test fun aDeliberateSkipIsReportedWithItsOwnReason() {
        assertEquals(GapReason.LOCATION_OFF, GapReason.classify(input(gap = 90 * min, skip = GapReason.LOCATION_OFF)))
        assertEquals(GapReason.PERMISSION_MISSING, GapReason.classify(input(gap = 90 * min, skip = GapReason.PERMISSION_MISSING)))
    }

    @Test fun noExpectedIntervalMeansNoVerdict() {
        assertNull(GapReason.classify(input(gap = 500 * min, expected = 0)))
    }
}
