package io.github.vipemee.hopmap.sync

/**
 * F9-4: which step of the desktop-app copy is due (pure, unit-tested). See docs/UPLOAD-LAYOUT.md
 * section 5.
 *
 * - Deltas OFF (default until the viewer reads them): the whole base is re-sealed every
 *   [resealIntervalMs] (setting, 1 h), as before, but without the raw trace.
 * - Deltas ON: the base is re-sealed at most every [baseIntervalMs] (setting, 24 h); in between, new
 *   filtered points go out as small delta files, at most one per [deltaMinIntervalMs] (setting).
 */
object ViewerCopyPlan {

    enum class Step { NONE, BASE, DELTA }

    fun next(
        paired: Boolean,
        deltaEnabled: Boolean,
        nowMs: Long,
        lastBaseMs: Long,
        lastUploadMs: Long,
        baseId: Long,
        newPoints: Boolean,
        resealIntervalMs: Long,
        baseIntervalMs: Long,
        deltaMinIntervalMs: Long,
    ): Step {
        if (!paired) return Step.NONE
        if (!deltaEnabled) return if (nowMs - lastBaseMs >= resealIntervalMs) Step.BASE else Step.NONE
        if (baseId == 0L || nowMs - lastBaseMs >= baseIntervalMs) return Step.BASE
        return if (newPoints && nowMs - lastUploadMs >= deltaMinIntervalMs) Step.DELTA else Step.NONE
    }
}
