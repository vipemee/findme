package io.github.vipemee.hopmap.location

import io.github.vipemee.hopmap.location.GnssDutyCycle.Sample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F3-2: duty-cycle rules of the vehicle GNSS request (synthetic samples). */
class GnssDutyCycleTest {
    private val p = GnssDutyCycle.Params()

    private fun steady(n: Int, speed: Float = 15f, bearing: Float = 90f) = List(n) { Sample(speed + (it % 2) * 0.3f, bearing) }

    @Test fun steadySpeedAndHeadingRelaxToTenSeconds() {
        assertEquals(10_000L, GnssDutyCycle.targetIntervalMs(steady(6), 5_000L, p))
    }

    @Test fun tooFewSamplesKeepTheBaseInterval() {
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(steady(5), 5_000L, p))
    }

    @Test fun aSpeedChangeKeepsTheBaseInterval() {
        val s = steady(5) + Sample(22f, 90f)
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(s, 5_000L, p))
    }

    @Test fun aTurnKeepsTheBaseIntervalAndWrapsAround360() {
        val turning = steady(5) + Sample(15f, 135f)
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(turning, 5_000L, p))
        val wrap = List(6) { Sample(15f, if (it % 2 == 0) 359f else 3f) } // 4 degrees apart across north
        assertEquals(10_000L, GnssDutyCycle.targetIntervalMs(wrap, 5_000L, p))
    }

    @Test fun missingSpeedOrBearingKeepsTheBaseInterval() {
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(List(6) { Sample(null, 90f) }, 5_000L, p))
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(List(6) { Sample(15f, null) }, 5_000L, p))
    }

    @Test fun slowCrawlIsNotSteadyCruising() {
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(steady(6, speed = 0.2f), 5_000L, p))
    }

    @Test fun relaxedNeverShortensAndCanBeSwitchedOff() {
        assertEquals(20_000L, GnssDutyCycle.targetIntervalMs(steady(6), 20_000L, p)) // base already slower
        assertEquals(5_000L, GnssDutyCycle.targetIntervalMs(steady(6), 5_000L, GnssDutyCycle.Params(relaxEnabled = false)))
    }

    @Test fun stopsAfterAMinuteWithoutMovementOnly() {
        assertFalse(GnssDutyCycle.shouldStopStationary(1_000_000L, 1_059_000L, p))
        assertTrue(GnssDutyCycle.shouldStopStationary(1_000_000L, 1_060_000L, p))
        assertFalse(GnssDutyCycle.shouldStopStationary(0L, 9_999_999L, p)) // never moved yet: not started counting
        assertFalse(GnssDutyCycle.shouldStopStationary(1_000_000L, 9_999_999L, GnssDutyCycle.Params(relaxEnabled = false)))
    }

    @Test fun aFixWithSpeedReopensTheRequest() {
        assertTrue(GnssDutyCycle.movedAgain(3f, p))
        assertFalse(GnssDutyCycle.movedAgain(0.1f, p))
        assertFalse(GnssDutyCycle.movedAgain(null, p))
    }
}
