package org.findme.app

import android.app.Application
import android.os.Looper
import android.os.StrictMode
import org.findme.app.auth.SecureStore
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.MlsKmpEngine
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile

/**
 * FindMe app entry point.
 *
 * Principles: no Google services (no Play Services, no FCM), end-to-end encryption
 * (MLS, RFC 9420) — the server cannot read any position — secrets stored encrypted
 * via the Android Keystore (EncryptedSharedPreferences, adapted from ShareMyLoc).
 */
class FindMeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        LogFile.init(this)
        // Log every uncaught crash (any thread) to findme.log BEFORE the process dies,
        // so a "FindMe s'arrête" leaves its full stack trace in the diagnostic log.
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                LogFile.log("Crash", "uncaught on thread '${t.name}': ${e.stackTraceToString()}")
                // Make the log recoverable without dev mode/adb: copy it to Downloads.
                // flush() first so the Crash line above is written before the copy.
                LogFile.flush()
                LogFile.exportToDownloads(this, "findme-crash")
            } catch (_: Exception) {
            }
            defaultHandler?.uncaughtException(t, e)
        }
        // Debug builds only: log every main-thread violation (disk, network, slow calls)
        // to findme.log + logcat, so a recurring ANR ("FindMe ne répond pas") leaves its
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
        org.findme.app.auth.MurenaClient.appContext = this
        org.findme.app.webdav.WebDavClient.appContext = this
        // Main-thread watchdog: if the UI looper is blocked > 5 s (the ANR threshold), dump
        // the main thread's stack to findme.log — release builds have no StrictMode, so this
        // is how an "App not responding" leaves its culprit in the exportable log.
        run {
            val mainThread = Looper.getMainLooper().thread
            val handler = android.os.Handler(Looper.getMainLooper())
            var lastTick = android.os.SystemClock.uptimeMillis()
            handler.post(object : Runnable {
                override fun run() {
                    val now = android.os.SystemClock.uptimeMillis()
                    val blockedMs = now - lastTick
                    lastTick = now
                    if (blockedMs > 5000) {
                        val st = Thread.getAllStackTraces()[mainThread]
                        val frames = st?.take(12)?.joinToString(" <- ") { it.toString() } ?: "?"
                        LogFile.log("Watchdog", "main thread blocked ${blockedMs} ms: $frames")
                    }
                    handler.postDelayed(this, 1000)
                }
            })
        }
        // SecureStore = EncryptedSharedPreferences = Android Keystore disk I/O: NEVER on the
        // main thread (startup ANR — see findme.log StrictMode DiskRead/DiskWrite bursts at
        // process start). MLS engine restore + sync alarm therefore run on a background thread;
        // MlsEngines.engine/soloEngine are @Volatile, safe to publish from here.
        Thread {
            try {
                // Preload MapLibre's 13 MB native lib OFF the main thread: once loaded,
                // MapLibre.getInstance() in MapActivity (UI thread, required by MapLibre)
                // is a cheap no-op instead of a multi-second APK read that triggered ANRs.
                try {
                    System.loadLibrary("maplibre")
                    LogFile.log("FindMeApp", "maplibre native lib preloaded")
                } catch (e: Throwable) {
                    LogFile.log("FindMeApp", "maplibre preload failed: ${e.message}")
                }
                // MLS engine (mls-kmp, RFC 9420) + restore of the encrypted persisted group state.
                // The MLS state is only restored if it matches the group of the saved session
                // (otherwise decryption of the active group's blobs would fail).
                var engine = MlsKmpEngine()
                val session = SecureStore.loadGroupSession(this)
                SecureStore.loadMlsState(this)?.let { state ->
                    try {
                        engine.importState(state)
                        if (session != null && engine.groupId != session.groupId) {
                            // State of an old group: discarded (inconsistent decryption).
                            LogFile.log("FindMeApp", "MLS state of another group ignored (${engine.groupId?.take(8)}… != ${session.groupId.take(8)}…)")
                            engine = MlsKmpEngine()
                        } else {
                            LogFile.log("FindMeApp", "MLS state restored (group ${engine.groupId?.take(8)}…, epoch ${engine.epoch})")
                        }
                    } catch (e: Exception) {
                        LogFile.log("FindMeApp", "MLS state restore failed: ${e.message}")
                    }
                }
                MlsEngines.engine = engine
                // Solo-mode MLS engine (ADR 15): restore of the persisted state, if any.
                val solo = MlsKmpEngine()
                SecureStore.loadSoloMlsState(this)?.let { state ->
                    try {
                        solo.importState(state)
                        LogFile.log("FindMeApp", "solo MLS state restored (group ${solo.groupId?.take(8)}…)")
                    } catch (e: Exception) {
                        LogFile.log("FindMeApp", "solo MLS state restore failed: ${e.message}")
                    }
                }
                MlsEngines.soloEngine = solo
                // Sync alarm at startup: also needed when no group session is active
                // (join request pending admin approval).
                SyncScheduler.enqueue(this)
            } catch (e: Exception) {
                LogFile.log("FindMeApp", "background init failed: ${e.stackTraceToString()}")
            }
        }.start()
    }
}
