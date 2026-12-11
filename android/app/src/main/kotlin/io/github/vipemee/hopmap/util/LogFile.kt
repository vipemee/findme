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

    // A1-10: account names travel inside WebDAV/OCS URLs (…/dav/files/<login>/…,
    // …/dav/uploads/<login>/…) and some exception messages; e-mail addresses may appear in
    // server errors. Every line is scrubbed before it reaches logcat or the file.
    private val DAV_USER = Regex("(/(?:remote\\.php/)?(?:web)?dav/(?:files|uploads|trashbin|versions)/)[^/\\s?#]+")
    private val EMAIL = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val CREDS_IN_URL = Regex("(https?://)[^/@\\s]+@")

    /** Removes account names, e-mail addresses and URL credentials from a log message. */
    fun redact(msg: String): String = msg
        .replace(DAV_USER, "$1<user>")
        .replace(EMAIL, "<email>")
        .replace(CREDS_IN_URL, "$1<creds>@")

    /**
     * F1-1: a log line never exceeds [maxChars] characters: the rest is replaced by "[+N chars]".
     * (A JSONException message embedding a whole payload once wrote a 199 KB line.) Newlines are
     * flattened so one call is always ONE line, which the line-based export relies on.
     */
    fun capLine(msg: String, maxChars: Int = DEFAULT_LINE_MAX_CHARS): String {
        val flat = if (msg.indexOf('\n') >= 0 || msg.indexOf('\r') >= 0) msg.replace("\r\n", " | ").replace('\n', ' ').replace('\r', ' ') else msg
        if (maxChars <= 0 || flat.length <= maxChars) return flat
        val marker = "[+${flat.length - maxChars} chars]"
        return flat.substring(0, maxChars) + marker
    }

    /** Short description of an exception for the log: class name + capped message, never a payload. */
    fun brief(e: Throwable, maxChars: Int = 120): String =
        e.javaClass.simpleName + ": " + capLine(e.message ?: "", maxChars)

    /** F1-2: the last [n] lines of [text] (each capped again, old logs may hold huge lines). */
    fun lastLines(text: String, n: Int, lineMaxChars: Int = DEFAULT_LINE_MAX_CHARS): String {
        if (n <= 0 || text.isEmpty()) return ""
        val lines = text.lines().let { if (it.isNotEmpty() && it.last().isEmpty()) it.dropLast(1) else it }
        return lines.takeLast(n).joinToString("\n") { capLine(it, lineMaxChars) }
    }

    /** Export text: the last [n] lines across the rotated and the current log. */
    fun exportTail(context: Context, n: Int, lineMaxChars: Int = DEFAULT_LINE_MAX_CHARS): String {
        flush()
        val cur = File(context.filesDir, FILE_NAME)
        val old = File(context.filesDir, "$FILE_NAME.old")
        val curText = if (cur.exists()) cur.readText() else ""
        val curLines = lastLines(curText, n, lineMaxChars)
        val have = if (curLines.isEmpty()) 0 else curLines.count { it == '\n' } + 1
        if (have >= n || !old.exists()) return curLines
        val oldLines = lastLines(old.readText(), n - have, lineMaxChars)
        return if (curLines.isEmpty()) oldLines else oldLines + "\n" + curLines
    }

    const val DEFAULT_LINE_MAX_CHARS = 400

    @Volatile private var lineMaxChars = DEFAULT_LINE_MAX_CHARS

    /** Applies the user setting (read off the main thread by the caller). */
    fun setLineMaxChars(v: Int) { lineMaxChars = v }

    @Synchronized
    fun log(tag: String, rawMsg: String) {
        val msg = capLine(redact(rawMsg), lineMaxChars)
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

}
