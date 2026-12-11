package io.github.vipemee.hopmap.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** F11: synthetic sequences only (arbitrary coordinates, no real data). */
class ImpliedSpeedTest {

    private val p = ImpliedSpeed.Params(
        maxAccM = 30f, windowSize = 6, gapMs = 120_000L, gapMaxSpanMs = 10_800_000L, maxSpeedMps = 70f, minPairs = 3,
    )
    private val lat0 = 45.0
    private val lon0 = 5.0
    private fun north(m: Double) = lat0 + m / 111_320.0

    /** Drives the window and the machine like a cycle does; gpsSpeed = GPS speed reading (null: none). */
    private class Rig(val p: ImpliedSpeed.Params, var m: MovementStateMachine) {
        var window: List<ImpliedSpeed.Good> = emptyList()
        var lastEvidence = ImpliedSpeed.Evidence()
        val changes = ArrayList<String>()

        fun cycle(
            tMs: Long, lat: Double, lon: Double, acc: Float, moving: Boolean, gpsSpeed: Float? = null,
            vehicleHoldMs: Long = 900_000L, downgradeMs: Long = 300_000L,
        ): MovementState {
            val (w, e) = ImpliedSpeed.observe(window, ImpliedSpeed.Good(lat, lon, tMs, acc), p)
            window = w
            lastEvidence = e
            val before = m.state
            m.evaluate(
                moving = moving, speedMps = gpsSpeed, speedAgeMs = 0L, nowMs = tMs,
                vehicleSpeedMps = 3.0f, walkingSpeedMps = 0.5f, speedMaxAgeMs = 300_000L,
                upgradeConfirmMs = 60_000L, downgradeAfterMs = downgradeMs, vehicleHoldMs = vehicleHoldMs,
                impliedSpeedMps = e.speedMps, impliedPairs = e.pairs, gapSpeedMps = e.gapSpeedMps, impliedMinPairs = p.minPairs,
            )
            if (m.state != before) changes.add("${before.label}->${m.state.label}")
            return m.state
        }
    }

    @Test
    fun `train with a GPS gap is vehicle from the first good fix after the gap`() {
        for (start in listOf(MovementState.WALKING, MovementState.STOPPED)) {
            val rig = Rig(p, MovementStateMachine(state = start))
            rig.cycle(0, lat0, lon0, 8f, moving = false)
            // GPS lost: 13 km in 13 min (about 16.7 m/s), then the first good fix.
            val s = rig.cycle(13 * 60_000L, north(13_000.0), lon0, 9f, moving = true, gpsSpeed = null)
            assertEquals(MovementState.VEHICLE, s)
            assertEquals(1, rig.changes.size)
            val e = rig.lastEvidence
            assertNotNull(e.gapSpeedMps)
            assertEquals(16.7f, e.gapSpeedMps!!, 0.2f)
            assertEquals("vehicle", ImpliedSpeed.classifyGap(e.gapSpeedMps, 3.0f, 0.5f))
        }
    }

    @Test
    fun `after the gap the vehicle is held while GPS has no speed`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.WALKING))
        rig.cycle(0, lat0, lon0, 8f, moving = false)
        rig.cycle(13 * 60_000L, north(13_000.0), lon0, 9f, moving = true)
        // The accelerometer (a phone in a train) says walking; the hold keeps the vehicle.
        var t = 13 * 60_000L
        repeat(10) { t += 30_000L; assertEquals(MovementState.VEHICLE, rig.cycle(t, north(13_000.0 + 500.0 * (it + 1)), lon0, 9f, moving = true)) }
    }

    @Test
    fun `walk at 1_4 m per s without GPS speed becomes walking after the confirmation time`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.STOPPED))
        var s = MovementState.STOPPED
        for (i in 0..24) s = rig.cycle(i * 5_000L, north(1.4 * 5 * i), lon0, 8f, moving = true)
        assertEquals(MovementState.WALKING, s)
        val v = rig.lastEvidence.speedMps!!
        assertTrue("implied $v", v in 1.0f..1.8f)
    }

    @Test
    fun `still phone with 8 m jitter and 15 m accuracy is never walking even when the accelerometer says moving`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.STOPPED))
        var maxState = MovementState.STOPPED
        for (i in 0..120) {
            val a = i * 2.4
            val dy = 8.0 * Math.sin(a)
            val dx = 8.0 * Math.cos(a) / (111_320.0 * Math.cos(Math.toRadians(lat0)))
            val s = rig.cycle(i * 5_000L, north(dy), lon0 + dx, 15f, moving = true)
            if (s.ordinal > maxState.ordinal) maxState = s
        }
        assertEquals(MovementState.STOPPED, maxState)
        assertEquals(0f, rig.lastEvidence.speedMps!!, 0.01f)
    }

    @Test
    fun `without the evidence the same jitter would read as walking (baseline)`() {
        val m = MovementStateMachine(state = MovementState.STOPPED)
        var s = MovementState.STOPPED
        for (i in 0..24) {
            s = m.evaluate(true, null, Long.MAX_VALUE, i * 5_000L, 3f, 0.5f, 300_000L, 60_000L, 300_000L)
        }
        assertEquals(MovementState.WALKING, s)
    }

    @Test
    fun `a walking GPS speed that the fixes do not confirm is treated as noise`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.STOPPED))
        var maxState = MovementState.STOPPED
        for (i in 0..40) {
            val s = rig.cycle(i * 5_000L, north(if (i % 2 == 0) 0.0 else 4.0), lon0, 12f, moving = true, gpsSpeed = 1.2f)
            if (s.ordinal > maxState.ordinal) maxState = s
        }
        assertEquals(MovementState.STOPPED, maxState)
    }

    @Test
    fun `traffic jam creeping then fast - upgrades on speed and the creep does not downgrade quickly`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.WALKING))
        var t = 0L
        var y = 0.0
        // Slow: 1 m/s for 3 min stays walking.
        repeat(36) { t += 5_000L; y += 5.0; assertEquals(MovementState.WALKING, rig.cycle(t, north(y), lon0, 6f, moving = true)) }
        // Fast: 15 m/s, vehicle within the confirmation time.
        var s = MovementState.WALKING
        repeat(20) { t += 5_000L; y += 75.0; s = rig.cycle(t, north(y), lon0, 6f, moving = true) }
        assertEquals(MovementState.VEHICLE, s)
        // Jam again at 1 m/s (hold disabled to test the hysteresis itself): no downgrade before 5 min.
        var t2 = t
        repeat(40) { t2 += 5_000L; y += 5.0; s = rig.cycle(t2, north(y), lon0, 6f, moving = true, vehicleHoldMs = 0L) } // 200 s
        assertEquals(MovementState.VEHICLE, s)
        repeat(30) { t2 += 5_000L; y += 5.0; s = rig.cycle(t2, north(y), lon0, 6f, moving = true, vehicleHoldMs = 0L) } // 350 s
        assertEquals(MovementState.WALKING, s)
    }

    @Test
    fun `bike at 5 m per s without GPS speed is vehicle`() {
        val rig = Rig(p, MovementStateMachine(state = MovementState.WALKING))
        var s = MovementState.WALKING
        for (i in 0..30) s = rig.cycle(i * 5_000L, north(25.0 * i), lon0, 8f, moving = true)
        assertEquals(MovementState.VEHICLE, s)
    }

    @Test
    fun `gap speed never downgrades`() {
        val m = MovementStateMachine(state = MovementState.VEHICLE)
        val s = m.evaluate(
            moving = false, speedMps = null, speedAgeMs = Long.MAX_VALUE, nowMs = 1_000_000L,
            vehicleSpeedMps = 3f, walkingSpeedMps = 0.5f, speedMaxAgeMs = 300_000L, upgradeConfirmMs = 60_000L,
            downgradeAfterMs = 300_000L, gapSpeedMps = 0.1f,
        )
        assertEquals(MovementState.VEHICLE, s)
    }

    @Test
    fun `gap longer than the span limit is not classified and a teleport is ignored`() {
        val w = ImpliedSpeed.observe(emptyList(), ImpliedSpeed.Good(lat0, lon0, 0L, 8f), p).first
        val r = ImpliedSpeed.observe(w, ImpliedSpeed.Good(north(50_000.0), lon0, 4 * 3_600_000L, 8f), p)
        assertNull(r.second.gapSpeedMps)
        assertEquals(1, r.first.size)
        // 50 km in 60 s = 833 m/s: teleport, no speed.
        val w2 = ImpliedSpeed.observe(w, ImpliedSpeed.Good(lat0, lon0, 30_000L, 8f), p).first
        val t = ImpliedSpeed.observe(w2, ImpliedSpeed.Good(north(50_000.0), lon0, 60_000L, 8f), p)
        assertTrue((t.second.speedMps ?: 0f) < 1f)
    }

    @Test
    fun `gap inside the accuracy circle is not a trip`() {
        val w = ImpliedSpeed.observe(emptyList(), ImpliedSpeed.Good(lat0, lon0, 0L, 20f), p).first
        val r = ImpliedSpeed.observe(w, ImpliedSpeed.Good(north(25.0), lon0, 600_000L, 20f), p)
        assertEquals(0f, r.second.gapSpeedMps!!, 0.001f)
        assertNull(ImpliedSpeed.classifyGap(r.second.gapSpeedMps, 3f, 0.5f))
    }

    @Test
    fun `window feature off and persistence round trip`() {
        val off = p.copy(windowSize = 0)
        val r = ImpliedSpeed.observe(emptyList(), ImpliedSpeed.Good(lat0, lon0, 0L, 8f), off)
        assertTrue(r.first.isEmpty())
        val w = listOf(ImpliedSpeed.Good(lat0, lon0, 1L, 8f), ImpliedSpeed.Good(north(10.0), lon0, 6_001L, 9.5f))
        assertEquals(w, ImpliedSpeed.fromJson(ImpliedSpeed.toJson(w)))
        assertTrue(ImpliedSpeed.fromJson("garbage").isEmpty())
    }

    @Test
    fun `isGood limits accuracy`() {
        assertTrue(ImpliedSpeed.isGood(12f, p))
        assertTrue(!ImpliedSpeed.isGood(30f, p))
        assertTrue(!ImpliedSpeed.isGood(null, p))
    }
}
