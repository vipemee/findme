package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.sync.CycleDecision.Action
import org.junit.Assert.assertEquals
import org.junit.Test

/** F5: the alarm takes over an overdue service, and an alarm at the due time runs the cycle (it used to be skipped). */
class CycleDecisionTest {
    private val min = 60_000L
    private val grace = 2 * min

    @Test fun anAliveServiceOnTimeKeepsItsCycle() {
        assertEquals(Action.LEAVE_TO_SERVICE, CycleDecision.decide(true, true, fixDueBeforeMs = 1_000 * min, nowMs = 1_001 * min, graceMs = grace))
        assertEquals(Action.LEAVE_TO_SERVICE, CycleDecision.decide(true, true, 0L, 5 * min, grace))
    }

    @Test fun aServiceOverdueByMoreThanTheGraceIsTakenOverByTheAlarm() {
        assertEquals(Action.RUN_SERVICE_OVERDUE, CycleDecision.decide(true, true, 1_000 * min, 1_000 * min + 3 * min, grace))
        // the owner's night: due at 22:50, the alarm fires at 03:03
        assertEquals(Action.RUN_SERVICE_OVERDUE, CycleDecision.decide(true, true, 1_000 * min, 1_000 * min + 253 * min, grace))
    }

    @Test fun anAlarmAtTheDueTimeRunsTheCycleWhenNoServiceRuns() {
        assertEquals(Action.RUN, CycleDecision.decide(false, true, 1_000 * min, 1_000 * min, grace))
        assertEquals(Action.RUN, CycleDecision.decide(false, true, 1_000 * min, 1_000 * min + 4 * min, grace))
    }

    @Test fun aSlotWakeBeforeTheDueTimeIsSlotOnly() {
        assertEquals(Action.SLOT_ONLY, CycleDecision.decide(false, true, 1_010 * min, 1_000 * min, grace))
    }

    @Test fun unpacedModeAlwaysRuns() {
        assertEquals(Action.RUN, CycleDecision.decide(false, false, 1_010 * min, 1_000 * min, grace))
    }
}
