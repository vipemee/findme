package io.github.vipemee.hopmap.sync

/**
 * F9-1: the pure rules of the upload scheduler (no Android, unit-tested). [UploadPacer] reads the
 * settings and the stored state and calls these functions.
 *
 * Recording and uploading are independent: the recording cycles only record; this schedule decides
 * WHEN the network is used and WHAT is sent. Every number comes from a user setting (AGENTS.md).
 */
object UploadSchedule {

    const val MIN_INTERVAL_MS = 60_000L
    const val MAX_INTERVAL_MS = 30 * 60_000L

    /** The first slot boundary strictly after [nowMs]: slots are aligned on multiples of [intervalMs]. */
    fun nextSlotAfter(nowMs: Long, intervalMs: Long): Long = (nowMs / intervalMs + 1) * intervalMs

    /** The user setting is kept between 1 and 30 minutes. */
    fun clampInterval(ms: Long): Long = ms.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    class Params(
        /** Normal slot length (setting, 1 to 30 minutes, default 5). */
        val baseMs: Long,
        /** Slot length while a group is active and the state is "vehicle" (live sharing); 0 = same as [baseMs]. */
        val groupVehicleMs: Long = 0L,
        /** Night mode (setting, default OFF, pending the owner's decision): longer slots after a still hour. */
        val nightEnabled: Boolean = false,
        val nightAfterMs: Long = 3_600_000L,
        val nightMs: Long = 15 * 60_000L,
    )

    /**
     * Slot length now. [stillSinceMs] = when the movement state became "stopped" (0 = not stopped).
     * Night mode lengthens, never shortens, and never applies while a group member may be watching in
     * vehicle state.
     */
    fun effectiveIntervalMs(p: Params, hasGroup: Boolean, vehicle: Boolean, stillSinceMs: Long, nowMs: Long): Long {
        val base = clampInterval(p.baseMs)
        if (vehicle) {
            return if (hasGroup && p.groupVehicleMs > 0L) clampInterval(p.groupVehicleMs).coerceAtMost(base) else base
        }
        if (p.nightEnabled && stillSinceMs > 0L && nowMs - stillSinceMs >= p.nightAfterMs) {
            return maxOf(base, clampInterval(p.nightMs))
        }
        return base
    }

    /**
     * The solo (account) part of a slot may run when its own interval elapsed. Slots can be shorter than
     * the solo interval (group live mode): a small tolerance keeps slot jitter from skipping a turn.
     */
    fun soloDue(nowMs: Long, lastSoloUploadMs: Long, soloIntervalMs: Long, toleranceMs: Long = 2_000L): Boolean =
        lastSoloUploadMs <= 0L || nowMs - lastSoloUploadMs >= soloIntervalMs - toleranceMs

    /** What a slot found. The upload happens only if at least one is true. */
    class Work(val queuedPoints: Boolean, val positionNewer: Boolean, val viewerCopyDue: Boolean)

    fun needsUpload(w: Work): Boolean = w.queuedPoints || w.positionNewer || w.viewerCopyDue

    /** Is the displayed position newer than the last published one? (unknown timestamp = not new) */
    fun positionIsNewer(currentTsMs: Long, lastPublishedTsMs: Long): Boolean =
        currentTsMs > 0L && currentTsMs > lastPublishedTsMs
}

/**
 * Hook for the conditional "watch request" check (F6) that rides on every slot. F6 implements it in WatchChecker (was a no-op): it sends
 * nothing and costs nothing. F6 replaces [impl] with a real If-None-Match request (and counts it with
 * UsageStats.check).
 */
object WatchCheck {
    fun interface Impl { fun check(context: android.content.Context) }

    @Volatile var impl: Impl = Impl { WatchChecker.run(it, force = true) }

    fun run(context: android.content.Context) = impl.check(context)
}
