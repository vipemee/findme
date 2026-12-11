package io.github.vipemee.hopmap.location

import io.github.vipemee.hopmap.location.PositionAcceptance.Fix
import io.github.vipemee.hopmap.location.PositionAcceptance.Params
import io.github.vipemee.hopmap.location.PositionAcceptance.State
import io.github.vipemee.hopmap.location.PositionAcceptance.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F2 / F8 acceptance rule, replayed on SYNTHETIC coordinates (no real data). */
class PositionAcceptanceTest {

    private val p = Params(
        maxAccuracyM = 100f, maxSpeedMps = 40f, nonGpsMaxSpeedMps = 10f,
        gpsGuardMs = 600_000L, staleRepeatMs = 120_000L,
        duplicateWindowMs = 2_000L, duplicateDistM = 1.0, outOfOrderToleranceMs = 5_000L,
    )

    private val lat0 = 10.0
    private val lon0 = 20.0
    private val t0 = 1_800_000_000_000L

    /** A point [northM] metres north of the origin. */
    private fun fix(northM: Double, tSec: Long, acc: Float?, gps: Boolean) =
        Fix(lat0 + northM / 111_195.0, lon0, t0 + tSec * 1000, acc, gps)

    private class Run(var s: State = State())

    /** Runs a fix through evaluate + advance, like PositionGate does. */
    private fun Run.feed(f: Fix, m: MovementState): Verdict {
        val v = PositionAcceptance.evaluate(s, f, m, p)
        s = PositionAcceptance.advance(s, f, v)
        return v
    }

    @Test
    fun `F8-5 coarse 8000 m, coarse 500 m, then a 6 m fix - only the last is shown`() {
        val r = Run(State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0))
        assertEquals(Verdict.REJECT_COARSE, r.feed(fix(300.0, 100, 8000f, false), MovementState.WALKING))
        assertEquals(Verdict.REJECT_COARSE, r.feed(fix(300.0, 102, 500f, false), MovementState.WALKING))
        assertEquals(Verdict.ACCEPT, r.feed(fix(150.0, 104, 6f, true), MovementState.WALKING))
    }

    @Test
    fun `missing accuracy is never shown`() {
        assertEquals(Verdict.REJECT_COARSE, PositionAcceptance.evaluate(State(), fix(0.0, 0, null, true), MovementState.WALKING, p))
    }

    @Test
    fun `F2-1 and F2-2 seven identical 50 m network fixes while walking, then a GPS fix 1 km away`() {
        val r = Run(State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0))
        for (i in 0 until 7) {
            assertEquals(Verdict.REJECT_NON_GPS_MOVING, r.feed(fix(1000.0, 240L * (i + 1), 50f, false), MovementState.WALKING))
        }
        assertEquals(Verdict.ACCEPT, r.feed(fix(1050.0, 240L * 8, 6f, true), MovementState.WALKING))
    }

    @Test
    fun `non-GPS fix is refused in a vehicle`() {
        val s = State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0)
        assertEquals(Verdict.REJECT_NON_GPS_MOVING, PositionAcceptance.evaluate(s, fix(500.0, 3600, 30f, false), MovementState.VEHICLE, p))
    }

    @Test
    fun `non-GPS fix is refused less than 10 minutes after a GPS fix even when stopped`() {
        val s = State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0)
        assertEquals(Verdict.REJECT_NON_GPS_AFTER_GPS, PositionAcceptance.evaluate(s, fix(20.0, 300, 30f, false), MovementState.STOPPED, p))
    }

    @Test
    fun `stopped indoors - a fresh non-GPS fix is allowed, its stale repeat is not`() {
        val r = Run(State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0))
        // 20 minutes after the last GPS fix, stopped
        assertEquals(Verdict.ACCEPT, r.feed(fix(25.0, 1200, 50f, false), MovementState.STOPPED))
        // same coordinates again after more than 2 minutes: stale cache
        assertEquals(Verdict.REJECT_STALE_REPEAT, r.feed(fix(25.0, 1400, 50f, false), MovementState.STOPPED))
        assertEquals(Verdict.REJECT_STALE_REPEAT, r.feed(fix(25.0, 3000, 50f, false), MovementState.STOPPED))
        // a different place is a new fix
        assertEquals(Verdict.ACCEPT, r.feed(fix(60.0, 3060, 50f, false), MovementState.STOPPED))
    }

    @Test
    fun `F2-2 same fix stored three times in the same second keeps one`() {
        val r = Run(State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0))
        assertEquals(Verdict.ACCEPT, r.feed(fix(40.0, 10, 8f, true), MovementState.WALKING))
        assertEquals(Verdict.REJECT_DUPLICATE, r.feed(fix(40.0, 10, 8f, true), MovementState.WALKING))
        assertEquals(
            Verdict.REJECT_DUPLICATE,
            r.feed(Fix(lat0 + 40.0 / 111_195.0, lon0, t0 + 10_400, 8f, true), MovementState.WALKING),
        )
    }

    @Test
    fun `F2-2 and F2-3 identical network fixes 3 km off a vehicle track are refused`() {
        val s = State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0 - 700_000L)
        assertEquals(Verdict.REJECT_NON_GPS_MOVING, PositionAcceptance.evaluate(s, fix(3000.0, 40, 50f, false), MovementState.VEHICLE, p))
        // even if the state were wrong (stopped), 75 m/s is an impossible jump
        assertEquals(Verdict.REJECT_TELEPORT, PositionAcceptance.evaluate(s, fix(3000.0, 40, 50f, false), MovementState.STOPPED, p))
    }

    @Test
    fun `F2-3 impossible speed between GPS fixes is rejected, a plausible one is kept`() {
        val s = State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0)
        assertEquals(Verdict.REJECT_TELEPORT, PositionAcceptance.evaluate(s, fix(20_000.0, 60, 5f, true), MovementState.VEHICLE, p))
        assertEquals(Verdict.ACCEPT, PositionAcceptance.evaluate(s, fix(1_100.0, 60, 5f, true), MovementState.VEHICLE, p)) // 18 m/s
    }

    @Test
    fun `a GPS fix is trusted over a non-GPS last point`() {
        val s = State(last = fix(0.0, 0, 50f, false))
        assertEquals(Verdict.ACCEPT, PositionAcceptance.evaluate(s, fix(5_000.0, 60, 5f, true), MovementState.WALKING, p))
    }

    @Test
    fun `F2-5 out of order GPS fixes are accepted as older, never as the last point, non-GPS ones are dropped`() {
        val r = Run(State(last = fix(0.0, 0, 5f, true), lastGpsMs = t0))
        assertEquals(Verdict.ACCEPT, r.feed(fix(1000.0, 100, 5f, true), MovementState.VEHICLE))
        assertEquals(Verdict.ACCEPT_OLDER, r.feed(fix(500.0, 60, 5f, true), MovementState.VEHICLE))
        assertEquals(1000.0, (r.s.last!!.lat - lat0) * 111_195.0, 1.0) // the live position did not go back
        assertEquals(
            Verdict.REJECT_OUT_OF_ORDER,
            PositionAcceptance.evaluate(State(last = fix(1000.0, 100, 5f, true)), fix(900.0, 60, 30f, false), MovementState.STOPPED, p),
        )
    }

    @Test
    fun `first fix with no history is accepted when precise`() {
        assertEquals(Verdict.ACCEPT, PositionAcceptance.evaluate(State(), fix(0.0, 0, 8f, true), MovementState.WALKING, p))
    }

    private fun MovementStateMachine.step(nowS: Long, speed: Float?, holdMs: Long) = evaluate(
        moving = true, speedMps = speed, speedAgeMs = if (speed != null) 0L else Long.MAX_VALUE,
        nowMs = nowS * 1000, vehicleSpeedMps = 8f, walkingSpeedMps = 0.8f, speedMaxAgeMs = 300_000L,
        upgradeConfirmMs = 60_000L, downgradeAfterMs = 300_000L, stepsDelta = null, vehicleHoldMs = holdMs,
    )

    @Test
    fun `F2-4 train - GPS lost after a vehicle-speed fix keeps the vehicle state for the hold time`() {
        val hold = 900_000L
        // 17.8 m/s (64 km/h) GPS fix, then GPS lost, accelerometer says "moving", cycles every 2 min
        val withHold = MovementStateMachine(state = MovementState.WALKING)
        withHold.step(1000, 17.8f, hold)
        assertEquals(MovementState.VEHICLE, withHold.step(1120, null, hold))
        assertEquals(MovementState.VEHICLE, withHold.step(1240, null, hold))
        // Without the hold (old behaviour) the state never leaves walking.
        val old = MovementStateMachine(state = MovementState.WALKING)
        old.step(1000, 17.8f, 0L)
        assertEquals(MovementState.WALKING, old.step(1120, null, 0L))
        assertEquals(MovementState.WALKING, old.step(1240, null, 0L))
        // After the hold the normal slow downgrade applies (walking candidate for 5 min).
        assertEquals(MovementState.VEHICLE, withHold.step(1000 + 900 + 60, null, hold))
        withHold.step(1000 + 900 + 130, null, hold)
        assertEquals(MovementState.WALKING, withHold.step(1000 + 900 + 130 + 310, null, hold))
    }

    @Test
    fun `gate state survives a JSON round trip and a rejected raw point carries the reason`() {
        val s = State(last = fix(1.0, 2, 3f, true), lastGpsMs = 42L, nonGps = fix(2.0, 3, null, false))
        assertEquals(s, PositionGate.stateFromJson(PositionGate.stateToJson(s)))
        assertEquals(State(), PositionGate.stateFromJson(null))
        assertEquals(State(), PositionGate.stateFromJson("not json"))
        val plain = """{"type":"Feature","properties":{"timestamp":"x"}}"""
        assertTrue(PositionGate.markRaw(plain, Verdict.REJECT_STALE_REPEAT).contains("\"rejected\":\"stale_repeat\""))
        assertEquals(plain, PositionGate.markRaw(plain, Verdict.ACCEPT))
        assertNull(PositionGate.parse("""{"geometry":null,"properties":{"event":"wake"}}"""))
        val net = PositionGate.parse("""{"geometry":{"type":"Point","coordinates":[20.0,10.0]},"properties":{"timestamp":"2026-12-10T06:54:53.000Z","accuracy_m":50.0,"provider":"network"}}""")!!
        assertFalse(net.gps)
        assertEquals(50f, net.accM!!, 0.001f)
        val reused = PositionGate.parse("""{"geometry":{"type":"Point","coordinates":[20.0,10.0]},"properties":{"timestamp":"2026-12-10T06:54:53.000Z","accuracy_m":5.0,"provider":"gps","reused_last_known":true}}""")!!
        assertFalse(reused.gps)
    }
}
