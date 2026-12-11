package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.location.MovementState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F3-3: the exact alarm (alarm icon, wakes Doze) only while walking or in a vehicle. */
class AlarmPolicyTest {
    @Test fun stoppedUsesOnlyTheInexactAlarm() {
        val p = AlarmPolicy.decide(MovementState.STOPPED, true)
        assertFalse(p.alarmClock)
        assertTrue(p.whileIdle)
    }

    @Test fun walkingAndVehicleKeepTheExactAlarmWhenTheSettingIsOn() {
        for (s in listOf(MovementState.WALKING, MovementState.VEHICLE)) {
            val p = AlarmPolicy.decide(s, true)
            assertTrue(p.alarmClock)
            assertTrue(p.whileIdle)
        }
    }

    @Test fun theAdvancedSettingOrAWatchRequestBringsTheExactAlarmBackWhileStopped() {
        assertTrue(AlarmPolicy.decide(MovementState.STOPPED, true, stoppedExact = true).alarmClock)
        assertTrue(AlarmPolicy.decide(MovementState.STOPPED, true, watched = true).alarmClock)
        assertFalse(AlarmPolicy.decide(MovementState.STOPPED, false, stoppedExact = true, watched = true).alarmClock)
    }

    @Test fun theSettingTurnsTheExactAlarmOffEverywhere() {
        for (s in MovementState.values()) assertFalse(AlarmPolicy.decide(s, false).alarmClock)
    }
}
