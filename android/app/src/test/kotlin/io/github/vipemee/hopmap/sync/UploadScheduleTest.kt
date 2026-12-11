package io.github.vipemee.hopmap.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F9-1 / F9-6: interval, only-if-new and night mode (pure, synthetic clock). */
class UploadScheduleTest {

    private val min = 60_000L
    private val base = UploadSchedule.Params(baseMs = 5 * min)

    @Test fun intervalIsClampedToOneToThirtyMinutes() {
        assertEquals(1 * min, UploadSchedule.clampInterval(1_000L))
        assertEquals(30 * min, UploadSchedule.clampInterval(99 * min))
        assertEquals(5 * min, UploadSchedule.clampInterval(5 * min))
    }

    @Test fun defaultIntervalIsFiveMinutesWhateverTheMovement() {
        val now = 10_000_000_000L
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(base, hasGroup = false, vehicle = true, stillSinceMs = 0, nowMs = now))
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(base, hasGroup = false, vehicle = false, stillSinceMs = 0, nowMs = now))
    }

    @Test fun groupInVehicleUsesTheShorterLiveInterval() {
        val p = UploadSchedule.Params(baseMs = 5 * min, groupVehicleMs = 1 * min)
        assertEquals(1 * min, UploadSchedule.effectiveIntervalMs(p, true, true, 0, 0))
        // No group, or not in a vehicle: unchanged.
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(p, false, true, 0, 0))
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(p, true, false, 0, 0))
        // A live interval longer than the base never lengthens the slot.
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(UploadSchedule.Params(5 * min, 20 * min), true, true, 0, 0))
    }

    @Test fun nightModeOffByDefaultKeepsFiveMinutes() {
        val now = 100 * 60 * min
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(base, false, false, stillSinceMs = now - 600 * min, nowMs = now))
    }

    @Test fun nightModeLengthensAfterAStillHourOnly() {
        val p = UploadSchedule.Params(baseMs = 5 * min, nightEnabled = true, nightAfterMs = 60 * min, nightMs = 15 * min)
        val now = 1_000 * min
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(p, false, false, stillSinceMs = now - 59 * min, nowMs = now))
        assertEquals(15 * min, UploadSchedule.effectiveIntervalMs(p, false, false, stillSinceMs = now - 60 * min, nowMs = now))
        // Not stopped (stillSince = 0): never night.
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(p, false, false, stillSinceMs = 0, nowMs = now))
        // Vehicle state is never night.
        assertEquals(5 * min, UploadSchedule.effectiveIntervalMs(p, false, true, stillSinceMs = now - 600 * min, nowMs = now))
    }

    @Test fun nightIntervalNeverShortensASlowerBase() {
        val p = UploadSchedule.Params(baseMs = 30 * min, nightEnabled = true, nightAfterMs = 60 * min, nightMs = 15 * min)
        assertEquals(30 * min, UploadSchedule.effectiveIntervalMs(p, false, false, 0L + 1, 600 * min))
    }

    @Test fun nothingIsUploadedWhenNothingIsNew() {
        assertFalse(UploadSchedule.needsUpload(UploadSchedule.Work(false, false, false)))
        assertTrue(UploadSchedule.needsUpload(UploadSchedule.Work(true, false, false)))
        assertTrue(UploadSchedule.needsUpload(UploadSchedule.Work(false, true, false)))
        assertTrue(UploadSchedule.needsUpload(UploadSchedule.Work(false, false, true)))
    }

    @Test fun positionNewerOnlyWhenStrictlyNewer() {
        assertTrue(UploadSchedule.positionIsNewer(2_000, 1_000))
        assertFalse(UploadSchedule.positionIsNewer(1_000, 1_000)) // "point not newer": skipped
        assertFalse(UploadSchedule.positionIsNewer(0, 1_000))
    }

    @Test fun soloPartFollowsItsOwnIntervalWhenSlotsAreShorter() {
        val solo = 5 * min
        assertTrue(UploadSchedule.soloDue(1_000 * min, 0, solo))
        assertFalse(UploadSchedule.soloDue(1_000 * min, 1_000 * min - 1 * min, solo))
        assertTrue(UploadSchedule.soloDue(1_000 * min, 1_000 * min - 5 * min + 1_000, solo)) // slot jitter tolerated
    }

    @Test fun slotsStayAlignedOnMultiples() {
        assertEquals(300_000L, UploadSchedule.nextSlotAfter(0L, 300_000L))
        assertEquals(600_000L, UploadSchedule.nextSlotAfter(300_000L, 300_000L))
    }
}
