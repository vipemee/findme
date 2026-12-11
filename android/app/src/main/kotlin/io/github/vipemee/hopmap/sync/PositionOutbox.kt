package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.util.LogFile

/**
 * Offline queue of positions (ADR 15): if the WebDAV backend (Murena) is temporarily
 * unavailable (network down, server down), the position is stored locally and re-sent in
 * chronological order as soon as the network is back, at the next foreground service cycle or
 * alarm wake-up.
 *
 * The queue lives in the encrypted local store (TraceStore, rows AES-GCM with a Keystore key);
 * points go back out MLS-encrypted via the usual publish. Each sent point is removed by its row
 * id, so a point queued during a flush is never lost (the old load-all / rewrite-rest was racy).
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
                val (id, geojson) = SecureStore.oldestPendingPosition(context) ?: break
                try {
                    publish(geojson)
                } catch (e: Exception) {
                    LogFile.log(TAG, "flush stopped (network still unavailable?): ${LogFile.brief(e)}")
                    break
                }
                SecureStore.removePendingPosition(context, id)
                sent++
            }
            if (sent > 0) LogFile.log(TAG, "$sent pending position(s) re-sent")
            return sent
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /** Number of positions pending upload. */
    fun pendingCount(context: Context): Int = SecureStore.pendingPositionCount(context)

    /** Adds a position to the queue (network unavailable). */
    fun enqueue(context: Context, geojson: String) {
        SecureStore.enqueuePendingPosition(context, geojson)
        LogFile.log(TAG, "position queued (total: ${pendingCount(context)})")
    }
}
