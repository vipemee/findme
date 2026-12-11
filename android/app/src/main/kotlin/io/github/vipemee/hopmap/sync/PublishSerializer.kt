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
