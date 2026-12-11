package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.sync.ViewerCopyPlan.Step
import org.junit.Assert.assertEquals
import org.junit.Test

/** F9-4: the viewer copy is a rare base plus small deltas; with deltas OFF the old hourly base stays. */
class ViewerCopyPlanTest {
    private val h = 3_600_000L
    private val now = 1_000 * h

    private fun step(
        paired: Boolean = true, delta: Boolean = true, lastBase: Long = now - 2 * h, lastUp: Long = now - 2 * h,
        baseId: Long = 1L, newPoints: Boolean = true,
    ) = ViewerCopyPlan.next(paired, delta, now, lastBase, lastUp, baseId, newPoints, h, 24 * h, 15 * 60_000L)

    @Test fun notPairedNothing() = assertEquals(Step.NONE, step(paired = false))

    @Test fun deltasOffKeepsTheHourlyBaseAndNeverADelta() {
        assertEquals(Step.BASE, step(delta = false, lastBase = now - h))
        assertEquals(Step.NONE, step(delta = false, lastBase = now - h + 1))
    }

    @Test fun deltasOnSendsDeltasBetweenDailyBases() {
        assertEquals(Step.DELTA, step())
        assertEquals(Step.BASE, step(lastBase = now - 24 * h))
        assertEquals(Step.BASE, step(baseId = 0L)) // first base with an id
    }

    @Test fun noNewPointsNoDeltaAndDeltasAreRateLimited() {
        assertEquals(Step.NONE, step(newPoints = false))
        assertEquals(Step.NONE, step(lastUp = now - 5 * 60_000L))
        assertEquals(Step.DELTA, step(lastUp = now - 15 * 60_000L))
    }
}
