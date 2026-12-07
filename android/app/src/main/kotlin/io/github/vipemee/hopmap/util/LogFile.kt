package io.github.vipemee.hopmap.util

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
 * filesDir/hopmap.log (readable without logcat/adb, e.g. MTP or `adb pull`).
 * Never write a secret (password, token) to it — statuses only.
 * Adapted from ShareMyLoc (LogFile).
 */
object LogFile {

    private const val FILE_NAME = "hopmap.log"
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
                // Rotate (keep hopmap.log.old) instead of deleting: the previous log holds the
                // evidence around an ANR or a recording gap, which a fresh log would erase.
                val cap = try {
                    io.github.vipemee.hopmap.auth.SecureStore.loadLogMaxBytes(ctx)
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

    /**
     * Blocks until all queued log lines are written. Called before exporting the log
     * from the crash handler, so the "Crash" line itself is included in the export.
     */
    fun flush() {
        try {
            ioExecutor.submit { }.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } catch (_: Exception) {
        }
    }

    /**
     * Copies hopmap.log to the public Downloads folder (via MediaStore on API 29+,
     * legacy external storage below) so the log can be recovered WITHOUT dev mode/adb
     * (e.g. after a crash, from MTP). Called by the crash handler in HopMapApp.
     */
    fun exportToDownloads(context: Context, label: String = "hopmap") {
        val ctx = appContext ?: context.applicationContext
        try {
            val f = File(ctx.filesDir, FILE_NAME)
            if (!f.exists()) return
            val name = "$label-${System.currentTimeMillis()}.log"
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/")
                }
                val uri = ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return
                ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { inp -> inp.copyTo(out) } }
            } else {
                @Suppress("DEPRECATION")
                val dir = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS)
                f.copyTo(File(dir, name), overwrite = true)
            }
            Log.d("LogFile", "log exported to Downloads/$name")
        } catch (e: Exception) {
            Log.d("LogFile", "export to Downloads failed: ${e.message}")
        }
    }
}
