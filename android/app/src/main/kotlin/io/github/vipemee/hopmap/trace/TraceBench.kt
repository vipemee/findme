package io.github.vipemee.hopmap.trace

/**
 * F4-1: switch used by DEBUG builds only (set from the debug-only receiver, see src/debug) to make the
 * "My trace" screen read the separate synthetic benchmark store instead of the real trace. It is
 * never set in a release build and never read by any upload code: synthetic data cannot leave the phone.
 */
object TraceBench {
    @Volatile var useBench: Boolean = false
}
