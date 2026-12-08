package io.github.vipemee.hopmap.sync

import org.junit.Assert.assertEquals
import org.junit.Test

/** A1-12: upload slots fall on wall-clock multiples of the interval, whatever the movement. */
class UploadPacerTest {

    @Test
    fun slotsAreAlignedAndStrictlyInTheFuture() {
        val i = 180_000L
        assertEquals(180_000L, UploadPacer.nextSlotAfter(0L, i))
        assertEquals(360_000L, UploadPacer.nextSlotAfter(180_000L, i)) // exactly on a slot: the next one
        assertEquals(360_000L, UploadPacer.nextSlotAfter(359_999L, i))
        // Two phones (or two cycles) at different moments within one slot agree on the boundary.
        assertEquals(UploadPacer.nextSlotAfter(1_000_090_000L, i), UploadPacer.nextSlotAfter(1_000_250_000L, i))
    }
}
