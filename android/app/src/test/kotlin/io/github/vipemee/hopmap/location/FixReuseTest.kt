package io.github.vipemee.hopmap.location

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A2-4: which fix obtained by another app may replace our own GPS fix. */
class FixReuseTest {

    private val now = 1_000_000_000L
    private fun fix(name: String, ageS: Long, acc: Float?, speed: Boolean = false) =
        FixReuse.Fix(name, now - ageS * 1000, acc, speed)

    private fun pick(vararg f: FixReuse.Fix<String>, requireSpeed: Boolean = false, lastUsedAgeS: Long = 3600) =
        FixReuse.pickBorrowable(f.toList(), now, 120_000L, 30f, requireSpeed, now - lastUsedAgeS * 1000)

    @Test
    fun recentAccurateFixIsReused() {
        assertEquals("nav", pick(fix("nav", 20, 8f)))
        assertEquals("best", pick(fix("ok", 10, 25f), fix("best", 30, 5f))) // most accurate wins
    }

    @Test
    fun oldCoarseOrOwnFixesAreNot() {
        assertNull(pick(fix("old", 300, 5f)))
        assertNull(pick(fix("coarse", 10, 80f)))
        assertNull(pick(fix("noacc", 10, null)))
        // Our own previous fix (not newer than the last one we used) is never reused.
        assertNull(pick(fix("ours", 20, 5f), lastUsedAgeS = 20))
    }

    @Test
    fun movingNeedsASpeed() {
        assertNull(pick(fix("still", 10, 5f, speed = false), requireSpeed = true))
        assertEquals("moving", pick(fix("moving", 10, 5f, speed = true), requireSpeed = true))
    }
}
