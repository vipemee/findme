package io.github.vipemee.hopmap.location

/**
 * F5-2: why was there a long gap between two recording cycles? (pure, unit-tested)
 *
 * The phone cannot always know, but it knows more than "nothing happened": whether the process was
 * restarted, whether a cycle was skipped on purpose and why, and how the cycle that ended the gap was
 * started (the app's own timer, a sync alarm delivered late, or a sync alarm that took over because the
 * app's own timer had not run). The answer is one short code stored as the optional `gap_reason`
 * property on the first point after the gap (filtered and raw trace) and in the `recording_gap` event.
 */
object GapReason {

    /** The process was started after the last cycle: killed by the system, swiped away, update or reboot. */
    const val PROCESS_RESTARTED = "process_restarted"
    /** A sync alarm ran the cycle, delivered later than asked (Doze, app standby bucket, battery optimisation). */
    const val ALARM_LATE = "alarm_late"
    /** The app's own wait did not end in time (deep sleep stops it); the sync alarm took the cycle over. */
    const val SERVICE_OVERDUE = "service_overdue"
    /** The app's own timer ran the cycle late (deep sleep). */
    const val TIMER_LATE = "timer_late"
    const val LOCATION_OFF = "location_off"
    const val PERMISSION_MISSING = "permission_missing"
    const val RECORDING_OFF = "recording_off"
    /** The cycles ran but no acceptable fix came (indoors, no GNSS). */
    const val NO_FIX = "no_fix"
    const val UNKNOWN = "unknown"

    /** Codes a cycle can report when it is skipped on purpose (`cycle_skipped` event). */
    val SKIP_CODES = setOf(LOCATION_OFF, PERMISSION_MISSING, RECORDING_OFF, NO_FIX)

    enum class Trigger { SERVICE_LOOP, ALARM, ALARM_SERVICE_OVERDUE }

    class Input(
        /** Time since the previous cycle started. */
        val gapMs: Long,
        /** How long the previous cycle declared it would wait (its interval). */
        val expectedMs: Long,
        /** A gap is reported above this many times the expected wait (setting `gap_detect_factor`). */
        val factor: Float,
        val trigger: Trigger,
        /** How late the alarm that started this cycle was delivered (alarm triggers only). */
        val alarmLateMs: Long,
        /** Beyond this the alarm counts as late (setting `alarm_late_ms`). */
        val alarmLateThresholdMs: Long,
        /** The process was born after the previous cycle. */
        val processRestarted: Boolean,
        /** Last reason a cycle was skipped on purpose, if it happened after the previous cycle began. */
        val skipReason: String?,
    )

    fun isGap(i: Input): Boolean = i.expectedMs > 0 && i.gapMs > (i.expectedMs * i.factor).toLong()

    /** The code for this gap, or null when there is no gap. */
    fun classify(i: Input): String? {
        if (!isGap(i)) return null
        return when {
            i.processRestarted -> PROCESS_RESTARTED
            i.skipReason != null -> i.skipReason
            i.trigger == Trigger.ALARM_SERVICE_OVERDUE -> SERVICE_OVERDUE
            i.trigger == Trigger.ALARM && i.alarmLateMs > i.alarmLateThresholdMs -> ALARM_LATE
            i.trigger == Trigger.SERVICE_LOOP -> TIMER_LATE
            else -> UNKNOWN
        }
    }
}

/** When this process started: a cycle whose previous cycle is older than this follows a restart. */
object ProcessClock {
    @Volatile var startedAtMs: Long = System.currentTimeMillis()
        private set

    /** Called once from the Application so the value is the real process start. */
    fun touch() { startedAtMs }
}
