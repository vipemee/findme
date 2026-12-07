package io.github.vipemee.hopmap.location

import org.junit.Assert.assertEquals
import org.junit.Test

class MovementStateMachineTest {

    private fun machine(state: MovementState = MovementState.STOPPED) =
        MovementStateMachine(state = state)

    private fun eval(
        m: MovementStateMachine,
        moving: Boolean,
        speed: Float?,
        now: Long,
        speedAge: Long = 0L,
    ): MovementState = m.evaluate(
        moving = moving,
        speedMps = speed,
        speedAgeMs = speedAge,
        nowMs = now,
        vehicleSpeedMps = 3.0f,
        walkingSpeedMps = 0.5f,
        speedMaxAgeMs = 300_000L,
        upgradeConfirmMs = 60_000L,
        downgradeAfterMs = 300_000L,
    )

    @Test
    fun `upgrade to vehicle is fast - confirmed after upgradeConfirmMs`() {
        val m = machine(MovementState.WALKING)
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = 10f, now = 1_000)) // candidate starts
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = 10f, now = 30_000))
        assertEquals(MovementState.VEHICLE, eval(m, moving = true, speed = 10f, now = 61_000)) // 60 s held
    }

    @Test
    fun `downgrade is slow - traffic jam does not reclassify`() {
        val m = machine(MovementState.VEHICLE)
        // Creeping in a jam: low speed but still moving (engine vibration).
        assertEquals(MovementState.VEHICLE, eval(m, moving = true, speed = 0.2f, now = 1_000))
        assertEquals(MovementState.VEHICLE, eval(m, moving = true, speed = 0.2f, now = 200_000))
        // Re-acceleration: fast upgrade back to vehicle.
        assertEquals(MovementState.VEHICLE, eval(m, moving = true, speed = 12f, now = 201_000))
        // Genuinely stopped (no motion, low speed) only after downgradeAfterMs.
        assertEquals(MovementState.VEHICLE, eval(m, moving = false, speed = 0f, now = 300_000))
        assertEquals(MovementState.STOPPED, eval(m, moving = false, speed = 0f, now = 601_000))
    }

    @Test
    fun `walking from stopped via accelerometer only - no speed`() {
        val m = machine(MovementState.STOPPED)
        assertEquals(MovementState.STOPPED, eval(m, moving = true, speed = null, now = 1_000))
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = null, now = 61_000))
    }

    @Test
    fun `stale speed is ignored`() {
        val m = machine(MovementState.STOPPED)
        // Speed 20 m/s but 10 min old (> speedMaxAgeMs): ignored, no motion -> stays stopped.
        assertEquals(MovementState.STOPPED, eval(m, moving = false, speed = 20f, now = 700_000, speedAge = 600_000))
    }

    @Test
    fun `fresh low speed overrides accelerometer - stopped detected despite moving=true`() {
        // Reported case: phone still (GPS speed=0 for 20 min) but accelerometer micro-vibrations
        // keep moving=true. Fresh speed below walkingSpeed must win: candidate STOPPED,
        // confirmed after downgradeAfterMs.
        val m = machine(MovementState.WALKING)
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = 0f, now = 1_000)) // candidate stopped starts
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = 0f, now = 200_000))
        assertEquals(MovementState.STOPPED, eval(m, moving = true, speed = 0f, now = 301_000)) // 300 s held
    }

    @Test
    fun `steps are walking evidence when speed is stale - and absent in a car`() {
        // No fresh speed (stale), accelerometer still, but the hardware counter moved → WALKING.
        val m = machine(MovementState.STOPPED)
        assertEquals(MovementState.STOPPED, m.evaluate(
            moving = false, speedMps = 20f, speedAgeMs = 600_000L, nowMs = 1_000L,
            vehicleSpeedMps = 3.0f, walkingSpeedMps = 0.5f, speedMaxAgeMs = 300_000L,
            upgradeConfirmMs = 60_000L, downgradeAfterMs = 300_000L, stepsDelta = 12L,
        ))
        assertEquals(MovementState.WALKING, m.evaluate(
            moving = false, speedMps = 20f, speedAgeMs = 600_000L, nowMs = 61_000L,
            vehicleSpeedMps = 3.0f, walkingSpeedMps = 0.5f, speedMaxAgeMs = 300_000L,
            upgradeConfirmMs = 60_000L, downgradeAfterMs = 300_000L, stepsDelta = 12L,
        ))
        // Same situation but 0 steps (e.g. in a car): stays STOPPED.
        val m2 = machine(MovementState.STOPPED)
        assertEquals(MovementState.STOPPED, m2.evaluate(
            moving = true, speedMps = null, speedAgeMs = 0L, nowMs = 200_000L,
            vehicleSpeedMps = 3.0f, walkingSpeedMps = 0.5f, speedMaxAgeMs = 300_000L,
            upgradeConfirmMs = 60_000L, downgradeAfterMs = 300_000L, stepsDelta = 0L,
        ))
    }

    @Test
    fun `candidate reset when evidence returns to current state`() {
        val m = machine(MovementState.STOPPED)
        eval(m, moving = true, speed = null, now = 1_000) // candidate walking since 1s
        eval(m, moving = false, speed = null, now = 30_000) // back to stopped: candidate reset
        assertEquals(MovementState.STOPPED, eval(m, moving = true, speed = null, now = 50_000)) // candidate restarts
        assertEquals(MovementState.WALKING, eval(m, moving = true, speed = null, now = 111_000))
    }
}
