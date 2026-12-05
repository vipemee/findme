package org.findme.app.sync

import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient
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
) {
    var attempt = 0
    while (true) {
        attempt++
        try {
            val points = try {
                val existing = dav.get(histUrl, creds)
                JSONObject(String(existing, Charsets.UTF_8)).optJSONArray("points") ?: JSONArray()
            } catch (e: Exception) {
                JSONArray() // 404 = first position of the day
            }
            points.put(blobB64)
            dav.put(histUrl, JSONObject().put("v", 1).put("points", points).toString().toByteArray(Charsets.UTF_8), creds)
            return
        } catch (e: Exception) {
            if (attempt >= maxAttempts.coerceAtLeast(1)) throw e
            LogFile.log(tag, "hist append conflict (attempt $attempt/$maxAttempts), re-reading and retrying: ${e.message}")
        }
    }
}
