package org.findme.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Internal diagnostic log: each line is also written to
 * filesDir/findme.log (readable without logcat/adb, e.g. MTP or `adb pull`).
 * Never write a secret (password, token) to it — statuses only.
 * Adapted from ShareMyLoc (LogFile).
 */
object LogFile {

    private const val FILE_NAME = "findme.log"
    private var appContext: Context? = null

    /**
     * File writes are queued on a single background thread: log() is called from the
     * main thread and from location callbacks, and a synchronous FileWriter there
     * blocks the caller (ANR risk on the UI thread).
     */
    private val ioExecutor = Executors.newSingleThreadExecutor()

    @Synchronized
    fun init(context: Context) {
        appContext = context.applicationContext
    }

    @Synchronized
    fun log(tag: String, msg: String) {
        try {
            Log.d(tag, msg)
        } catch (ignored: Exception) {
            // unit tests: android.util.Log is not mocked
        }
        val ctx = appContext ?: return
        val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) +
            " " + tag + ": " + msg + "\n"
        ioExecutor.execute {
            try {
                val f = File(ctx.filesDir, FILE_NAME)
                // Rotate (keep findme.log.old) instead of deleting: the previous log holds the
                // evidence around an ANR or a recording gap, which a fresh log would erase.
                val cap = try {
                    org.findme.app.auth.SecureStore.loadLogMaxBytes(ctx)
                } catch (e: Exception) {
                    2L * 1024 * 1024
                }
                if (f.length() > cap) {
                    val old = File(ctx.filesDir, "$FILE_NAME.old")
                    if (old.exists()) old.delete()
                    f.renameTo(old)
                }
                FileWriter(f, true).use { it.write(line) }
            } catch (ignored: Exception) {
            }
        }
    }
}
