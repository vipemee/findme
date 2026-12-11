package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.location.MovementState

/**
 * F3-3: which alarm types arm the next wake-up (pure, unit-tested).
 *
 * - `setAlarmClock` is EXACT, fires in Doze and shows the alarm icon: it is kept only where timing
 *   matters, i.e. while walking or in a vehicle (fix intervals of 15 s to 2 min cannot wait for the
 *   inexact window, and the other type is limited by Android to about one alarm per 9 minutes while
 *   the device is idle). It is the user setting `use_alarm_clock`, default on.
 * - `setAndAllowWhileIdle` is INEXACT (the system batches it), needs no exact-alarm permission and
 *   still fires in Doze: it is always armed, and it is the ONLY alarm while the phone is stopped (the
 *   next fix is 5 to 15 minutes away and the upload slot is 5 minutes: a few minutes of slack are
 *   fine and the exact alarm and its icon are avoided).
 */
object AlarmPolicy {

    class Plan(val alarmClock: Boolean, val whileIdle: Boolean)

    fun decide(state: MovementState, useAlarmClockSetting: Boolean): Plan {
        val exactNeeded = state != MovementState.STOPPED
        return Plan(alarmClock = useAlarmClockSetting && exactNeeded, whileIdle = true)
    }
}
