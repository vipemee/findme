package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * A1-12, optional "fixed upload schedule" (Settings, off by default).
 *
 * Positions are end-to-end encrypted, but the server sees WHEN files are written, and the app
 * writes more often while moving: the write times alone reveal when the user leaves, travels
 * and stops. With this option, GPS fixes keep their usual pace but are only recorded on the
 * phone; ALL network traffic (own position, queued history, members' positions) happens on
 * wall-clock-aligned slots of a fixed length, identical whether the user moves or not.
 * Cost: what others see can be up to one slot late.
 */
object UploadPacer {

    private const val TAG = "UploadPacer"

    fun enabled(context: Context): Boolean = SecureStore.loadFixedUploadEnabled(context)

    private fun intervalMs(context: Context): Long = SecureStore.loadFixedUploadIntervalMs(context).coerceAtLeast(1_000L)

    /** The first slot boundary strictly after [nowMs]: slots are aligned on multiples of [intervalMs]. */
    fun nextSlotAfter(nowMs: Long, intervalMs: Long): Long = (nowMs / intervalMs + 1) * intervalMs

    /** Time of the next slot (stored; initialised or repaired if missing or too far ahead). */
    fun nextSlot(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val interval = intervalMs(context)
        var t = SecureStore.loadNextUploadSlotTs(context)
        if (t <= 0L || t > nowMs + interval) {
            t = nextSlotAfter(nowMs, interval)
            SecureStore.saveNextUploadSlotTs(context, t)
        }
        return t
    }

    fun isDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean =
        enabled(context) && nowMs >= nextSlot(context, nowMs)

    /** Records [geojson] for the next slot (only when there is a Murena account to back it up to). */
    fun defer(context: Context, geojson: String) {
        if (SecureStore.loadAccount(context) != null) PositionOutbox.enqueue(context, geojson)
    }

    /** One slot: every upload and download of the cycle, at once. Never throws. */
    suspend fun runSlot(context: Context) {
        val now = System.currentTimeMillis()
        // Next slot stored FIRST: a double alarm delivery or a crash cannot replay this slot.
        SecureStore.saveNextUploadSlotTs(context, nextSlotAfter(now, intervalMs(context)))
        try {
            val engine = MlsEngines.await(SecureStore.loadEngineInitTimeoutMs(context))
            val session = SecureStore.loadGroupSession(context)
            val account = SecureStore.loadAccount(context)
            val current = SecureStore.loadOwnLastPosition(context)
            if (session != null) {
                try {
                    val sync = GroupSync.forSession(WebDavClient(), MlsEngines.forGroup(session.groupId), session, account) // A0-5
                    if (current != null) sync.publishSlot(context, current)
                    sync.syncPositions(context)
                    sync.purgeRetention()
                } catch (e: Exception) {
                    LogFile.log(TAG, "group slot error: ${LogFile.brief(e)}")
                }
            }
            if (account != null) {
                try {
                    val dav = WebDavClient()
                    val base = dav.findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                    val solo = SoloSync.prepare(context, dav, account, base, SecureStore.getOrCreateMemberId(context))
                    val batch = SecureStore.pendingPositionBatch(context, SecureStore.loadFixedUploadBatchMax(context))
                    solo.publishSlot(context, batch.map { it.second }, current)
                    batch.forEach { SecureStore.removePendingPosition(context, it.first) }
                    solo.purgeRetention(SecureStore.loadUserRetentionDays(context))
                    io.github.vipemee.hopmap.pairing.Pairing.resealViewerIfDue(context, solo)
                } catch (e: Exception) {
                    LogFile.log(TAG, "solo slot error (queue kept): ${LogFile.brief(e)}")
                }
            }
            LogFile.log(TAG, "upload slot done")
        } catch (e: Exception) {
            LogFile.log(TAG, "upload slot skipped: ${LogFile.brief(e)}")
        }
    }
}
