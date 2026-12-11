package io.github.vipemee.hopmap.sync

import android.content.Context

/** F6 stub, replaced in the watch-request commit: is a watch lease active? */
object WatchMode {
    fun active(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean = false
}
