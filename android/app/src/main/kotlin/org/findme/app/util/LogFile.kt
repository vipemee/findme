package org.findme.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Internal diagnostic log: each line is also written to
 * filesDir/findme.log (readable without logcat/adb, e.g. MTP or `adb pull`).
 * Never write a secret (password, token) to it — statuses only.
 * Adapted from ShareMyLoc (LogFile).
 */
object LogFile {

    private const val FILE_NAME = "findme.log"
    private var appContext: Context? = null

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
        try {
            val f = File(ctx.filesDir, FILE_NAME)
            if (f.length() > 512 * 1024) {
                f.delete() // cap the debug file
            }
            val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) +
                " " + tag + ": " + msg + "\n"
            FileWriter(f, true).use { it.write(line) }
        } catch (ignored: Exception) {
        }
    }
}
