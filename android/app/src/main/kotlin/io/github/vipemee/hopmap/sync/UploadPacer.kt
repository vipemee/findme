package io.github.vipemee.hopmap.sync

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.location.MovementState
import io.github.vipemee.hopmap.location.PositionPolicy
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * The upload scheduler (A1-12, generalised by F9-1; pure rules in [UploadSchedule]).
 *
 * Recording and uploading are independent. GPS fixes keep their usual pace but are only RECORDED on
 * the phone (queued in the outbox); ALL network traffic (own position, queued history, members'
 * positions) happens on wall-clock-aligned slots of a fixed length: default 5 minutes, setting 1 to
 * 30 minutes, ON by default since F9. Per slot: a cheap check (hook for the watch request, F6,
 * [WatchCheck]: does nothing yet) and an upload ONLY when something new exists (queued filtered
 * points, a position newer than the last published one, a viewer-copy step due).
 *
 * Privacy side effect (A1-12): the write times no longer follow the movement. They do skip slots
 * with nothing new (owner decision F9: less traffic and less shared data wins).
 * Cost: what others see can be up to one slot late (see docs/UPLOAD-LAYOUT.md).
 */
object UploadPacer {

    private const val TAG = "UploadPacer"

    fun enabled(context: Context): Boolean = SecureStore.loadFixedUploadEnabled(context)

    /** Nothing to upload to (no account, no group): no slot wake-up is needed. */
    fun hasUploadTarget(context: Context): Boolean =
        SecureStore.loadAccount(context) != null || SecureStore.loadGroupSession(context) != null

    private fun params(context: Context) = UploadSchedule.Params(
        baseMs = SecureStore.loadFixedUploadIntervalMs(context),
        groupVehicleMs = SecureStore.loadGroupVehicleUploadIntervalMs(context),
        nightEnabled = SecureStore.loadNightModeEnabled(context),
        nightAfterMs = SecureStore.loadNightAfterMs(context),
        nightMs = SecureStore.loadNightIntervalMs(context),
    )

    /** Slot length now (group live in vehicle state, night mode when it is on). */
    fun intervalMs(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val state = MovementState.fromLabel(SecureStore.loadMovementClass(context))
        return UploadSchedule.effectiveIntervalMs(
            params(context),
            hasGroup = SecureStore.loadGroupSession(context) != null,
            vehicle = state == MovementState.VEHICLE,
            stillSinceMs = SecureStore.loadStillSinceMs(context),
            nowMs = nowMs,
        )
    }

    /** The solo (account) upload interval: the group live shortcut does not apply to it. */
    private fun soloIntervalMs(context: Context, nowMs: Long): Long =
        UploadSchedule.effectiveIntervalMs(
            params(context), hasGroup = false, vehicle = false,
            stillSinceMs = SecureStore.loadStillSinceMs(context), nowMs = nowMs,
        )

    /** The first slot boundary strictly after [nowMs]: slots are aligned on multiples of [intervalMs]. */
    fun nextSlotAfter(nowMs: Long, intervalMs: Long): Long = UploadSchedule.nextSlotAfter(nowMs, intervalMs)

    /** Time of the next slot (stored; initialised or repaired if missing or too far ahead). */
    fun nextSlot(context: Context, nowMs: Long = System.currentTimeMillis()): Long {
        val interval = intervalMs(context, nowMs)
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

    /** One slot: check, then every upload and download of the cycle at once. Never throws. */
    suspend fun runSlot(context: Context) {
        val now = System.currentTimeMillis()
        // Next slot stored FIRST: a double alarm delivery or a crash cannot replay this slot.
        SecureStore.saveNextUploadSlotTs(context, nextSlotAfter(now, intervalMs(context, now)))
        try {
            // F6 hook: the conditional watch-request check (If-None-Match) rides here. Nothing yet.
            WatchCheck.run(context)
            StatusPublisher.publishSolo(context) // F10: only when changed or the promise runs out
            val session = SecureStore.loadGroupSession(context)
            val account = SecureStore.loadAccount(context)
            val current = SecureStore.loadOwnLastPosition(context)
            var uploaded = false
            val doPurge = purgeDue(context, now)
            if (session != null) {
                try {
                    MlsEngines.await(SecureStore.loadEngineInitTimeoutMs(context))
                    val sync = GroupSync.forSession(WebDavClient(), MlsEngines.forGroup(session.groupId), session, account) // A0-5
                    if (current != null) { sync.publishSlot(context, current); uploaded = true }
                    sync.syncPositions(context)
                    if (doPurge) sync.purgeRetention()
                } catch (e: Exception) {
                    LogFile.log(TAG, "group slot error: ${LogFile.brief(e)}")
                }
            }
            if (account != null && UploadSchedule.soloDue(now, SecureStore.loadLastSoloUploadTs(context), soloIntervalMs(context, now))) {
                try {
                    val work = UploadSchedule.Work(
                        queuedPoints = SecureStore.pendingPositionCount(context) > 0,
                        positionNewer = UploadSchedule.positionIsNewer(
                            current?.let { PositionPolicy.timestampMs(it) } ?: 0L,
                            SecureStore.loadLastPublishedTs(context),
                        ),
                        viewerCopyDue = io.github.vipemee.hopmap.pairing.Pairing.viewerCopyDue(context, now),
                    )
                    if (!UploadSchedule.needsUpload(work)) {
                        LogFile.log(TAG, "slot: nothing new, no upload")
                    } else {
                        MlsEngines.await(SecureStore.loadEngineInitTimeoutMs(context))
                        val dav = WebDavClient()
                        val base = dav.findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                        val solo = SoloSync.prepare(context, dav, account, base, SecureStore.getOrCreateMemberId(context))
                        val batch = SecureStore.pendingPositionBatch(context, SecureStore.loadFixedUploadBatchMax(context))
                        solo.publishSlot(context, batch.map { it.second }, current)
                        batch.forEach { SecureStore.removePendingPosition(context, it.first) }
                        SecureStore.saveLastSoloUploadTs(context, now)
                        StatusPublisher.noteNetwork(context, true)
                        if (doPurge) solo.purgeRetention(SecureStore.loadUserRetentionDays(context))
                        io.github.vipemee.hopmap.pairing.Pairing.resealViewerIfDue(context, solo)
                        io.github.vipemee.hopmap.util.UsageStats.global.uploadSlot()
                        uploaded = true
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "solo slot error (queue kept): ${LogFile.brief(e)}")
                    if (e is java.net.UnknownHostException || e is java.net.SocketTimeoutException || e is java.net.ConnectException) StatusPublisher.noteNetwork(context, false)
                }
            }
            LogFile.log(TAG, "upload slot done (uploaded=$uploaded, next slot in ${intervalMs(context, now) / 1000} s)")
        } catch (e: Exception) {
            LogFile.log(TAG, "upload slot skipped: ${LogFile.brief(e)}")
        }
    }

    /** The cooperative retention purge lists the folders: once per purge interval (default 6 h), not per slot. */
    private fun purgeDue(context: Context, now: Long): Boolean {
        if (now - SecureStore.loadLastPurgeTs(context) < SecureStore.loadPurgeIntervalMs(context)) return false
        SecureStore.saveLastPurgeTs(context, now)
        return true
    }
}
