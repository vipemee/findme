package io.github.vipemee.hopmap.debugbench

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import io.github.vipemee.hopmap.store.TraceStore
import io.github.vipemee.hopmap.trace.TraceBench
import io.github.vipemee.hopmap.util.LogFile
import kotlin.concurrent.thread

/** DEBUG builds only: runs one benchmark command (see [BenchReceiver]) and stops. */
class BenchService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("bench", "Benchmark (debug)", NotificationManager.IMPORTANCE_MIN))
        val n = Notification.Builder(this, "bench").setContentTitle("HopMap benchmark (debug build)").setSmallIcon(android.R.drawable.ic_menu_info_details).build()
        startForeground(4242, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val cmd = intent?.getStringExtra("cmd") ?: ""
        val days = intent?.getIntExtra("days", 30) ?: 30
        thread(name = "bench-$cmd") {
            try {
                val store = TraceStore.bench(this)
                when (cmd) {
                    "gen" -> {
                        val t0 = System.currentTimeMillis()
                        store.clearTraces()
                        val g = SyntheticTrace.generate(days, System.currentTimeMillis())
                        store.insertBulk(TraceStore.KIND_FILTERED, g.filtered)
                        store.insertBulk(TraceStore.KIND_RAW, g.raw)
                        LogFile.log("Bench", "generated days=$days filtered=${g.filtered.size} raw=${g.raw.size} in ${System.currentTimeMillis() - t0} ms")
                    }
                    "on" -> TraceBench.useBench = true
                    "off" -> TraceBench.useBench = false
                    "clear" -> { TraceBench.useBench = false; store.clearTraces(); LogFile.log("Bench", "bench store cleared") }
                    "count" -> LogFile.log("Bench", "bench store filtered=${store.countTrace(TraceStore.KIND_FILTERED)} raw=${store.countTrace(TraceStore.KIND_RAW)} useBench=${TraceBench.useBench}")
                    "pipeline" -> {
                        // F4-1: the screen path without the map: rows from the store, geometry (what MapActivity does off the main thread).
                        val t0 = System.currentTimeMillis()
                        val rows = store.loadTraceRows(TraceStore.KIND_FILTERED)
                        val t1 = System.currentTimeMillis()
                        val g = io.github.vipemee.hopmap.trace.TraceGeometry.compute(
                            io.github.vipemee.hopmap.trace.TraceData(rows),
                            io.github.vipemee.hopmap.trace.TraceGeometry.Params(
                                io.github.vipemee.hopmap.auth.SecureStore.loadTraceSimplifyM(this).toDouble(),
                                io.github.vipemee.hopmap.auth.SecureStore.loadTraceMaxPoints(this),
                                io.github.vipemee.hopmap.auth.SecureStore.loadTraceDetailMaxPoints(this), 300.0,
                            ),
                        )
                        val t2 = System.currentTimeMillis()
                        LogFile.log("Bench", "pipeline rows=${rows.size} load=${t1 - t0} ms geometry=${t2 - t1} ms line=${g?.lineCount} segments=${g?.segmentCount} json=${(g?.segmentsJson?.length ?: 0) + (g?.lineJson?.length ?: 0) + (g?.detailJson?.length ?: 0)} B")
                    }
                    "evcost" -> {
                        // F11-5: CPU cost of the added work of one cycle (window JSON + implied speed + geojson parse + machine), synthetic fixes, nothing saved.
                        val p = io.github.vipemee.hopmap.location.ImpliedSpeed.Params(30f, 6, 120_000L, 10_800_000L, 40f, 3)
                        val n = 2000
                        var window: List<io.github.vipemee.hopmap.location.ImpliedSpeed.Good> = emptyList()
                        val m = io.github.vipemee.hopmap.location.MovementStateMachine()
                        val t0 = System.nanoTime()
                        for (i in 0 until n) {
                            val g = "{\"type\":\"Feature\",\"geometry\":{\"type\":\"Point\",\"coordinates\":[${-30.0 + i * 0.0001},${10.0 + i * 0.0001}]},\"properties\":{\"timestamp\":\"2026-01-01T00:00:00.000Z\",\"accuracy_m\":8.0,\"provider\":\"gps\"}}"
                            val fix = io.github.vipemee.hopmap.location.PositionGate.parse(g)!!
                            val w0 = io.github.vipemee.hopmap.location.ImpliedSpeed.fromJson(io.github.vipemee.hopmap.location.ImpliedSpeed.toJson(window))
                            val (w, e) = io.github.vipemee.hopmap.location.ImpliedSpeed.observe(w0, io.github.vipemee.hopmap.location.ImpliedSpeed.Good(fix.lat, fix.lon, i * 5000L, 8f), p)
                            window = w
                            m.evaluate(true, null, Long.MAX_VALUE, i * 5000L, 3f, 0.5f, 300_000L, 60_000L, 300_000L, impliedSpeedMps = e.speedMps, impliedPairs = e.pairs, gapSpeedMps = e.gapSpeedMps)
                        }
                        LogFile.log("Bench", "F11 evidence cost: ${(System.nanoTime() - t0) / n / 1000} us per cycle (n=$n)")
                    }
                    "migstat" -> LogFile.log("Bench", "real store enc counts (0=legacy,1=data key,2=unreadable): ${TraceStore.get(this).encStats()} filtered=${TraceStore.get(this).countTrace(TraceStore.KIND_FILTERED)} raw=${TraceStore.get(this).countTrace(TraceStore.KIND_RAW)}")
                    "realload" -> {
                        // Read-only timing of the owner's real filtered trace (counts and times only).
                        val t0 = System.currentTimeMillis()
                        val rows = TraceStore.get(this).loadTraceRows(TraceStore.KIND_FILTERED)
                        LogFile.log("Bench", "real filtered rows=${rows.size} loaded in ${System.currentTimeMillis() - t0} ms")
                    }
                    "load" -> {
                        val t0 = System.currentTimeMillis()
                        val a = store.loadTrace(TraceStore.KIND_FILTERED)
                        LogFile.log("Bench", "loadTrace filtered ${a.length()} points in ${System.currentTimeMillis() - t0} ms")
                    }
                }
            } catch (e: Exception) {
                LogFile.log("Bench", "error: ${e.message}")
            } finally {
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }
}
