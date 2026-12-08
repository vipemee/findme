package io.github.vipemee.hopmap.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A2-2: a pending upgrade schedules the next fix at the candidate's (faster) pace. */
class AdaptiveIntervalTest {

    @Test
    fun pendingUpgradeUsesTheCandidatePace() {
        assertEquals(MovementState.WALKING, AdaptiveInterval.effectiveState(MovementState.STOPPED, MovementState.WALKING))
        assertEquals(MovementState.VEHICLE, AdaptiveInterval.effectiveState(MovementState.STOPPED, MovementState.VEHICLE))
        assertEquals(MovementState.VEHICLE, AdaptiveInterval.effectiveState(MovementState.WALKING, MovementState.VEHICLE))
    }

    @Test
    fun pendingDowngradeOrNoCandidateKeepsTheCurrentPace() {
        assertEquals(MovementState.VEHICLE, AdaptiveInterval.effectiveState(MovementState.VEHICLE, MovementState.STOPPED))
        assertEquals(MovementState.STOPPED, AdaptiveInterval.effectiveState(MovementState.STOPPED, null))
    }

    @Test
    fun aTripStartIsConfirmedInMinutesNotAStoppedInterval() {
        val r = AdaptiveInterval.DEFAULT_RANGES
        val d = AdaptiveInterval.next(AdaptiveInterval.effectiveState(MovementState.STOPPED, MovementState.WALKING), r)
        assertTrue("next fix in $d ms", d <= r.walking().third)
        assertTrue(d < r.stopped().second)
    }
}
