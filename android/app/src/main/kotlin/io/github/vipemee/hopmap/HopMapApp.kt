package io.github.vipemee.hopmap

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.mls.MlsKmpEngine
import io.github.vipemee.hopmap.sync.SyncScheduler
import io.github.vipemee.hopmap.util.LogFile

/**
 * HopMap app entry point.
 *
 * Principles: no Google services (no Play Services, no FCM), end-to-end encryption
 * (MLS, RFC 9420) — the server cannot read any position — secrets stored encrypted
 * via the Android Keystore (EncryptedSharedPreferences, adapted from ShareMyLoc).
 */
class HopMapApp : Application() {

    override fun onCreate() {
        super.onCreate()
        io.github.vipemee.hopmap.location.ProcessClock.touch() // F5-2: process start time, for the gap reason
        LogFile.init(this)
        // Log every uncaught crash (any thread) to hopmap.log BEFORE the process dies,
        // so a "HopMap s'arrête" leaves its full stack trace in the diagnostic log.
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                LogFile.log("Crash", "uncaught on thread '${t.name}': ${e.stackTraceToString()}")
                // The log stays in private storage (A1-10): it is no longer copied to the public
                // Downloads folder, where any app with storage access could read it. The user
                // exports it on request (Settings > diagnostic export).
                LogFile.flush()
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(t, e)
        }
        // Debug builds only: log every main-thread violation (disk, network, slow calls)
        // to hopmap.log + logcat, so a recurring ANR ("HopMap ne répond pas") leaves its
        // culprit in the diagnostic log instead of being a mystery.
        if (BuildConfig.DEBUG) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder()
                    .detectAll()
                    .penaltyLog()
                    .penaltyListener(java.util.concurrent.Executor { it.run() }) { v ->
                        // Log the violation type + the top stack frames, so the culprit is identifiable.
                        val frames = v.stackTrace.take(8).joinToString(" <- ") { it.toString() }
                        LogFile.log("StrictMode", "main-thread violation: $v | $frames")
                    }
                    .build()
            )
            StrictMode.setVmPolicy(
                StrictMode.VmPolicy.Builder()
                    .detectAll()
                    .penaltyLog()
                    .build()
            )
        }
        // App context for the HTTP clients, so their timeouts are user settings (AGENTS.md rule).
        io.github.vipemee.hopmap.auth.MurenaClient.appContext = this
        io.github.vipemee.hopmap.webdav.WebDavClient.appContext = this
        // Main-thread watchdog: if the UI looper is blocked > 5 s (the ANR threshold), dump
        // the main thread's stack to hopmap.log — release builds have no StrictMode, so this
        // is how an "App not responding" leaves its culprit in the exportable log.
        // The main looper only bumps a tick; a BACKGROUND thread checks it and samples the main
        // stack WHILE it is blocked (a check run on the main looper itself only ever saw the
        // stack after the block was over, i.e. its own frame).
        run {
            val mainThread = Looper.getMainLooper().thread
            val handler = android.os.Handler(Looper.getMainLooper())
            val lastTick = java.util.concurrent.atomic.AtomicLong(android.os.SystemClock.uptimeMillis())
            handler.post(object : Runnable {
                override fun run() {
                    lastTick.set(android.os.SystemClock.uptimeMillis())
                    handler.postDelayed(this, 1000)
                }
            })
            Thread({
                var reported = 0L
                val thresholdMs = SecureStore.loadWatchdogBlockMs(this) // read here, off the main thread
                while (true) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { return@Thread }
                    val tick = lastTick.get()
                    val blockedMs = android.os.SystemClock.uptimeMillis() - tick
                    if (blockedMs > thresholdMs && tick != reported) {
                        reported = tick
                        val frames = mainThread.stackTrace.take(16).joinToString(" <- ") { it.toString() }
                        LogFile.log("Watchdog", "main thread blocked ${blockedMs} ms: $frames")
                    }
                }
            }, "main-watchdog").apply { isDaemon = true }.start()
        }
        // SecureStore = EncryptedSharedPreferences = Android Keystore disk I/O: NEVER on the
        // main thread (startup ANR — see hopmap.log StrictMode DiskRead/DiskWrite bursts at
        // process start). MLS engine restore + sync alarm therefore run on a background thread;
        // MlsEngines.engine/soloEngine are @Volatile, safe to publish from here.
        Thread {
            try {
                // One-time: groups joined before per-group consent existed keep receiving
                // positions (must run before any new join is saved, A1-7).
                SecureStore.isGroupSharingEnabled(this, "")
                // F1: log line cap and counter interval come from the settings (off the main thread).
                LogFile.setLineMaxChars(SecureStore.loadLogLineMaxChars(this))
                io.github.vipemee.hopmap.util.UsageStats.global.intervalMs = SecureStore.loadStatsIntervalMs(this)
                // Preload MapLibre's 13 MB native lib OFF the main thread: once loaded,
                // MapLibre.getInstance() in MapActivity (UI thread, required by MapLibre)
                // is a cheap no-op instead of a multi-second APK read that triggered ANRs.
                // Only when the process starts for the UI: alarm wakes / sticky service restarts
                // must not pay a 13 MB native load they never use.
                if (isUiProcessStart()) {
                    try {
                        System.loadLibrary("maplibre")
                        LogFile.log("HopMapApp", "maplibre native lib preloaded")
                    } catch (e: Throwable) {
                        LogFile.log("HopMapApp", "maplibre preload failed: ${e.message}")
                    }
                }
                logPreviousExitReasons()
                // MLS engine (mls-kmp, RFC 9420) + restore of the encrypted persisted group state.
                // The MLS state is only restored if it matches the group of the saved session
                // (otherwise decryption of the active group's blobs would fail).
                // A0-5: one state PER GROUP. One-time migration of the old single state: it is
                // filed under the group it belongs to (it used to be discarded on a mismatch).
                SecureStore.loadMlsState(this)?.let { state ->
                    try {
                        val legacy = MlsEngines.newGroupEngine(this)
                        legacy.importState(state)
                        legacy.groupId?.let { gid ->
                            if (SecureStore.loadMlsStateFor(this, gid) == null) SecureStore.saveMlsStateFor(this, gid, state)
                            LogFile.log("HopMapApp", "MLS state moved to its group (${gid.take(8)}…)")
                        }
                        SecureStore.clearLegacyMlsState(this)
                    } catch (e: Exception) {
                        LogFile.log("HopMapApp", "legacy MLS state migration failed: ${e.message}")
                    }
                }
                MlsEngines.init(this, MlsEngines.newGroupEngine(this))
                SecureStore.loadGroupSession(this)?.let { s ->
                    val e = MlsEngines.forGroup(s.groupId)
                    LogFile.log("HopMapApp", "MLS state restored (group ${s.groupId.take(8)}…, epoch ${e.epoch})")
                }
                // Solo-mode MLS engine (ADR 15): restore of the persisted state, if any.
                // Same lock as SoloSync.prepare: only one of them initialises the solo engine.
                synchronized(MlsEngines.soloInitLock) {
                    if (MlsEngines.soloEngine == null) {
                        val solo = MlsEngines.newSoloEngine(this)
                        SecureStore.loadSoloMlsState(this)?.let { state ->
                            try {
                                solo.importState(state)
                                LogFile.log("HopMapApp", "solo MLS state restored (group ${solo.groupId?.take(8)}…)")
                            } catch (e: Exception) {
                                LogFile.log("HopMapApp", "solo MLS state restore failed: ${e.message}")
                            }
                        }
                        MlsEngines.soloEngine = solo
                    }
                }
                // Sync alarm at startup: also needed when no group session is active
                // (join request pending admin approval).
                SyncScheduler.enqueue(this)
            } catch (e: Exception) {
                LogFile.log("HopMapApp", "background init failed: ${e.stackTraceToString()}")
            }
        }.start()
    }

    /** True when the process was started for an activity (foreground importance), not a receiver/service. */
    private fun isUiProcessStart(): Boolean = try {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        info.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    } catch (_: Exception) {
        true
    }

    /**
     * API 30+: the system keeps why the previous process died, and for an ANR the full thread
     * dump. Logged once per exit (timestamp remembered) — this is the real ANR culprit, from
     * release builds too, with no main-thread watchdog guesswork.
     */
    private fun logPreviousExitReasons() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return
        try {
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val prefs = getSharedPreferences("exit_info", MODE_PRIVATE) // timestamps only, no personal data
            val lastSeen = prefs.getLong("last_exit_ts", 0L)
            val exits = am.getHistoricalProcessExitReasons(packageName, 0, 5).filter { it.timestamp > lastSeen }
            for (e in exits.sortedBy { it.timestamp }) {
                LogFile.log("ExitInfo", "previous exit: reason=${e.reason} importance=${e.importance} ts=${e.timestamp} desc=${e.description}")
                if (e.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                    val trace = e.traceInputStream?.bufferedReader()?.use { r ->
                        // Main thread section only, bounded.
                        val all = r.readText()
                        val start = all.indexOf("\"main\"")
                        if (start >= 0) all.substring(start, minOf(all.length, start + 4000)) else all.take(4000)
                    }
                    if (trace != null) LogFile.log("ExitInfo", "ANR main thread:\n$trace")
                }
            }
            exits.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("last_exit_ts", it).apply() }
        } catch (e: Exception) {
            LogFile.log("ExitInfo", "exit info unavailable: ${e.message}")
        }
    }
}
