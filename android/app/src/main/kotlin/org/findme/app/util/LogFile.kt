package org.findme.app.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Journal de diagnostic interne : chaque ligne est aussi écrite dans
 * filesDir/findme.log (lisible sans logcat/adb, ex. MTP ou `adb pull`).
 * Ne jamais y écrire de secret (mot de passe, token) — uniquement des statuts.
 * Repris de ShareMyLoc (LogFile).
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
        Log.d(tag, msg)
        val ctx = appContext ?: return
        try {
            val f = File(ctx.filesDir, FILE_NAME)
            if (f.length() > 512 * 1024) {
                f.delete() // borne le fichier de debug
            }
            val line = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) +
                " " + tag + ": " + msg + "\n"
            FileWriter(f, true).use { it.write(line) }
        } catch (ignored: Exception) {
        }
    }
}
