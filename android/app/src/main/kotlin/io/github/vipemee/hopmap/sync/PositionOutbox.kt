package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.util.LogFile
import org.json.JSONArray

/**
 * Offline queue of positions (ADR 15): if the WebDAV backend (Murena) is
 * temporarily unavailable (network down, server down), the current position is stored
 * locally in cleartext in SecureStore and re-sent in chronological order as soon as the
 * network is back — at the next foreground service cycle or the 15-min alarm wake-up.
 *
 * No MLS encryption here: the local cache is in EncryptedSharedPreferences (Keystore),
 * and points go back out encrypted via the usual publish.
 */
object PositionOutbox {

    private const val TAG = "PositionOutbox"

    /**
     * Tries to send the pending positions, from oldest to newest.
     * Stops at the first network error (the rest stay queued).
     * Returns the number of positions sent.
     */
    fun flush(context: Context, publish: (geojson: String) -> Unit): Int {
        // Serialize with the other publishers (foreground service / daemon): the lock is
        // reentrant, so the publish() callback re-entering publishPosition is fine.
        PublishSerializer.lock.lock()
        try {
        var sent = 0
        while (true) {
            val pending = SecureStore.loadPendingPositions(context)
            if (pending.length() == 0) break
            val first = pending.optString(0, "")
            if (first.isEmpty()) break
            try {
                publish(first)
                // Send OK: remove the point from the queue.
                val rest = JSONArray()
                for (i in 1 until pending.length()) rest.put(pending.get(i))
                SecureStore.savePendingPositions(context, rest)
                sent++
            } catch (e: Exception) {
                LogFile.log(TAG, "flush stopped (network still unavailable?): ${e.message}")
                break
            }
        }
        if (sent > 0) LogFile.log(TAG, "$sent pending position(s) re-sent")
        return sent
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /** Number of positions pending upload. */
    fun pendingCount(context: Context): Int = SecureStore.loadPendingPositions(context).length()

    /** Adds a position to the queue (network unavailable). */
    fun enqueue(context: Context, geojson: String) {
        SecureStore.enqueuePendingPosition(context, geojson)
        LogFile.log(TAG, "position queued (total: ${pendingCount(context)})")
    }
}
