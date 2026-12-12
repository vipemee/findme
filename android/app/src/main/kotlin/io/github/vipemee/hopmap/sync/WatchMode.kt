package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore

/** F6: is a watch lease active, and the pace it asks for (docs/WATCH-REQUEST.md section 6). */
object WatchMode {

    fun state(context: Context): WatchRequest.State = WatchRequest.State.fromJson(SecureStore.loadWatchStateJson(context))

    fun save(context: Context, s: WatchRequest.State) = SecureStore.saveWatchStateJson(context, s.toJson())

    fun active(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        SecureStore.loadWatchEnabled(context) && state(context).leaseUntil > nowMs

    fun until(context: Context): Long = state(context).leaseUntil

    /** While watched the fix interval is at most the watch pace; otherwise unchanged. */
    fun capInterval(context: Context, intervalMs: Long, nowMs: Long = System.currentTimeMillis()): Long =
        if (active(context, nowMs)) minOf(intervalMs, SecureStore.loadWatchFixIntervalMs(context)) else intervalMs

    /** Grace before the alarm takes over an overdue service: short while watched. */
    fun overdueGraceMs(context: Context, nowMs: Long = System.currentTimeMillis()): Long =
        if (active(context, nowMs)) SecureStore.loadWatchFixIntervalMs(context) else SecureStore.loadServiceOverdueGraceMs(context)

    /** Duplicate-delivery window of the alarm: shorter than the watch pace while watched. */
    fun dedupeMs(context: Context, nowMs: Long = System.currentTimeMillis()): Long =
        if (active(context, nowMs)) SecureStore.loadWatchFixIntervalMs(context) / 2 else SecureStore.loadMotionCycleMinIntervalMs(context)

    fun retryMs(context: Context, nowMs: Long = System.currentTimeMillis()): Long =
        if (active(context, nowMs)) SecureStore.loadWatchFixIntervalMs(context) else SecureStore.loadOverdueRetryMs(context)
}
