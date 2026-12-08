package io.github.vipemee.hopmap.location

/** A2-4: pure choice of a fix to reuse (JVM-testable, no Android types). */
object FixReuse {
    /**
     * A2-4: the fix worth reusing instead of starting the GPS, or null. [Fix] keeps this pure and
     * unit-testable (android.location.Location is not available in JVM tests).
     */
    class Fix<T>(val item: T, val timeMs: Long, val accuracyM: Float?, val hasSpeed: Boolean)

    fun <T> pickBorrowable(
        candidates: List<Fix<T>>,
        nowMs: Long,
        maxAgeMs: Long,
        maxAccuracyM: Float,
        requireSpeed: Boolean,
        lastUsedSensorMs: Long,
    ): T? = candidates
        .filter { it.timeMs > lastUsedSensorMs && nowMs - it.timeMs in 0..maxAgeMs }
        .filter { it.accuracyM != null && it.accuracyM <= maxAccuracyM }
        .filter { !requireSpeed || it.hasSpeed }
        .minByOrNull { it.accuracyM!! }
        ?.item
}
