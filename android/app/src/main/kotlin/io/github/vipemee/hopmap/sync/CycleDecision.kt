package io.github.vipemee.hopmap.sync

/**
 * F5: what a sync alarm should do about the recording cycle (pure, unit-tested). The inputs are read
 * BEFORE the alarm's own safety net touches the stored schedule.
 */
object CycleDecision {

    enum class Action {
        /** The foreground service is alive and on time: it runs the cycle. */
        LEAVE_TO_SERVICE,
        /** The service is overdue (its wait runs on the uptime clock, which deep sleep stops): run the cycle here. */
        RUN_SERVICE_OVERDUE,
        /** Paced mode and the next fix is not due yet: this wake-up was for the upload slot only. */
        SLOT_ONLY,
        /** Run the cycle here. */
        RUN,
    }

    fun decide(serviceRunning: Boolean, paced: Boolean, fixDueBeforeMs: Long, nowMs: Long, graceMs: Long): Action {
        if (serviceRunning) {
            return if (fixDueBeforeMs <= 0L || nowMs - fixDueBeforeMs < graceMs) Action.LEAVE_TO_SERVICE else Action.RUN_SERVICE_OVERDUE
        }
        return if (paced && nowMs < fixDueBeforeMs) Action.SLOT_ONLY else Action.RUN
    }
}
