package io.github.vipemee.hopmap.debugbench

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * DEBUG builds only. F4-1: fills a SEPARATE store (hopmap_bench.db) with synthetic data and switches
 * the "My trace" screen to it, so the real trace is never touched and nothing synthetic can be uploaded.
 *
 *   adb shell am broadcast -n io.github.vipemee.hopmap/.debugbench.BenchReceiver --es cmd gen --ei days 30
 *   ... --es cmd on | off | clear | count | load
 * The work runs in a short foreground service so that the process is not killed halfway.
 */
class BenchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val i = Intent(context, BenchService::class.java)
            .putExtra("cmd", intent.getStringExtra("cmd") ?: return)
            .putExtra("days", intent.getIntExtra("days", 30))
        context.startForegroundService(i)
    }
}
