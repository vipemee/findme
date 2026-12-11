package io.github.vipemee.hopmap.sync

import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock

/**
 * Serializes all position publishes within the process: the foreground service loop,
 * the daemon alarm (SyncReceiver) and a manual refresh run on different IO threads and
 * would otherwise race on pos/ (out-of-order last-writer-wins PUTs) and on hist/
 * (lost updates on the read-modify-write append). The lock is reentrant so nested calls
 * on the same thread (e.g. PositionOutbox.flush → publishPosition) don't deadlock.
 */
object PublishSerializer {
    val lock = ReentrantLock()
}

/**
 * Conflict-tolerant history append: GET the day's blob array, append, PUT it back.
 * On a write conflict (another writer got there first) the array is re-read and the
 * append retried, up to [maxAttempts] (user setting). The caller must hold
 * [PublishSerializer.lock] so same-process writers cannot interleave.
 */
internal fun appendHistPoint(
    dav: WebDavClient,
    histUrl: String,
    creds: DavCredentials,
    blobB64: String,
    tag: String,
    maxAttempts: Int,
) = appendHistPoints(dav, histUrl, creds, listOf(blobB64), tag, maxAttempts)

/**
 * Appends several blobs in ONE read-modify-write (batch backup: one GET+PUT per day file instead
 * of one per point). Only a real 404 means "no file yet" — any other read error aborts instead of
 * overwriting the day file with just the new points (A0-9). The write is conditional on the ETag
 * read (If-Match), or If-None-Match: * when creating, so a concurrent writer (other device,
 * viewer) causes a 412 → re-read and retry instead of a lost update.
 */
internal fun appendHistPoints(
    dav: WebDavClient,
    histUrl: String,
    creds: DavCredentials,
    blobsB64: List<String>,
    tag: String,
    maxAttempts: Int,
) {
    if (blobsB64.isEmpty()) return
    var attempt = 0
    while (true) {
        attempt++
        try {
            var etag: String? = null
            var exists = true
            val points = try {
                val (existing, et) = dav.getWithEtag(histUrl, creds)
                etag = et
                JSONObject(String(existing, Charsets.UTF_8)).optJSONArray("points") ?: JSONArray()
            } catch (e: WebDavClient.NotFoundException) {
                exists = false
                JSONArray() // real 404 = first position of the day
            }
            for (b in blobsB64) points.put(b)
            val body = JSONObject().put("v", 1).put("points", points).toString().toByteArray(Charsets.UTF_8)
            if (exists && etag == null) {
                // Server sent no ETag: conditional write impossible, plain PUT (same-process
                // writers are still serialised by PublishSerializer.lock).
                dav.put(histUrl, body, creds)
            } else {
                dav.putConditional(histUrl, body, creds, ifMatch = etag)
            }
            return
        } catch (e: Exception) {
            if (attempt >= maxAttempts.coerceAtLeast(1)) throw e
            LogFile.log(tag, "hist append conflict (attempt $attempt/$maxAttempts), re-reading and retrying: ${LogFile.brief(e)}")
        }
    }
}

// ---------------------------------------------------------------------------------------------
// F9-2: history layout 2 (docs/UPLOAD-LAYOUT.md): one small create-only file per upload batch,
// hist/<UTC day>/<HHMM>-<n>.bin. Never read back, never rewritten.
// ---------------------------------------------------------------------------------------------

private fun utc(pattern: String, ms: Long): String =
    java.text.SimpleDateFormat(pattern, java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        .format(java.util.Date(ms))

/** `hist/<day>/<HHMM>-<n>.bin` relative to [histUrl]'s parent: the path of batch [n] uploaded at [nowMs]. */
internal fun histBatchPath(nowMs: Long, n: Int): String = "${utc("yyyy-MM-dd", nowMs)}/${utc("HHmm", nowMs)}-$n.bin"

/**
 * Writes ONE batch file under [histUrl] (= `<root>/hist`). Create-only (`If-None-Match: *`): a 412
 * (name taken) tries the next counter; a 409 (day folder missing) creates the folder once and retries.
 * The caller removes the points from its queue only after this returns. Returns the relative path.
 */
internal fun putHistBatch(
    dav: WebDavClient,
    histUrl: String,
    creds: DavCredentials,
    blobsB64: List<String>,
    nowMs: Long,
    tag: String,
    maxNames: Int = 50,
): String {
    require(blobsB64.isNotEmpty())
    val body = JSONObject().put("v", 1).put("points", JSONArray(blobsB64)).toString().toByteArray(Charsets.UTF_8)
    var madeFolder = false
    var n = 0
    while (true) {
        val rel = histBatchPath(nowMs, n)
        try {
            dav.putConditional("$histUrl/$rel", body, creds, ifMatch = null)
            return rel
        } catch (e: WebDavClient.PreconditionFailedException) {
            n++
            if (n >= maxNames) throw e
        } catch (e: WebDavClient.ConflictException) {
            if (madeFolder) throw e
            madeFolder = true
            dav.mkcol("$histUrl/${rel.substringBefore('/')}", creds)
            LogFile.log(tag, "hist day folder created, retrying the batch")
        }
    }
}

/** Day (UTC midnight, ms) named by a hist entry name: `YYYY-MM-DD.bin` (layout 1) or `YYYY-MM-DD` (layout 2 folder). */
internal fun histDayOf(name: String): Long? {
    val base = name.removeSuffix(".bin")
    if (!Regex("\\d{4}-\\d{2}-\\d{2}").matches(base)) return null
    return try {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.parse(base)?.time
    } catch (_: Exception) { null }
}

/**
 * Every history file to read, both layouts: legacy day files and the `*.bin` of each day folder,
 * restricted to days at or after [cutoffMs] (0 = all). A listing error is an error (never "empty").
 */
internal fun listHistFiles(dav: WebDavClient, histUrl: String, creds: DavCredentials, cutoffMs: Long): List<String> {
    val out = mutableListOf<String>()
    for (e in dav.list(histUrl, creds)) {
        val name = e.href.trimEnd('/').substringAfterLast('/')
        val day = histDayOf(name) ?: continue
        if (cutoffMs > 0 && day + 24L * 60 * 60 * 1000 <= cutoffMs) continue // whole day before the cutoff
        if (e.isCollection) {
            for (f in dav.list(e.href, creds)) if (!f.isCollection && f.href.endsWith(".bin")) out += f.href
        } else if (e.href.endsWith(".bin")) {
            out += e.href
        }
    }
    return out
}
