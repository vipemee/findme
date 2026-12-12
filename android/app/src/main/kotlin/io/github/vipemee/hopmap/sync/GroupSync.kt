package io.github.vipemee.hopmap.sync

import android.content.Context
import android.util.Base64
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.DavMode
import io.github.vipemee.hopmap.mls.GroupConfig
import io.github.vipemee.hopmap.mls.GroupSession
import io.github.vipemee.hopmap.mls.MlsEngine
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Group sync (MVP, no push — ADR 14 adapted):
 * - send: current position MLS-encrypted in pos/<memberId>.bin (rewritten at each send) and
 *   appended in hist/YYYY-MM-DD/<memberId>.bin (JSON array of base64 MLS blobs, rewritten);
 * - receive: PROPFIND Depth:1 polling + ETags (only new/modified files are
 *   downloaded and decrypted), processing of relayed MLS messages in mls/;
 * - cooperative purge of hist/ older than the group retention (ADR 9).
 *
 * One file per member rewritten: no write conflict, no unbounded growth
 * for the current position.
 */
class GroupSync(
    private val dav: WebDavClient,
    private val engine: MlsEngine,
    private val session: GroupSession,
    private val creds: DavCredentials,
) {

    companion object {
        private const val TAG = "GroupSync"

        /**
         * A2-6: verified positions by file URL, with the ETag they were read at. The map polls
         * every member file (all = true); an unchanged file is served from here instead of being
         * downloaded and decrypted again. Process memory only (never persisted).
         */
        private val positionCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

        /**
         * Workplan section 7, fix 1: right after a join completes or a member is approved (new
         * epoch), republish the last known position at once so the others do not wait for the
         * next background cycle. Best effort: a failure only means the normal cycle publishes.
         */
        fun publishLastKnownNow(context: Context, dav: WebDavClient, engine: MlsEngine, session: GroupSession) {
            try {
                val last = SecureStore.loadOwnLastPosition(context) ?: return
                forSession(dav, engine, session, SecureStore.loadAccount(context)).publishPosition(context, last)
                LogFile.log(TAG, "position published right after the group change")
            } catch (e: Exception) {
                LogFile.log(TAG, "immediate publish skipped: ${LogFile.brief(e)}")
            }
        }

        /** Builds the sync client for a session: Murena account (admin) or public link (member). */
        fun forSession(
            dav: WebDavClient,
            engine: MlsEngine,
            session: GroupSession,
            account: MurenaClient.AppCredentials?,
        ): GroupSync {
            val creds = when (session.davMode) {
                DavMode.ACCOUNT -> {
                    val a = account ?: throw IllegalStateException("Admin session without a Murena account")
                    DavCredentials.Account(a.loginName, a.appPassword)
                }
                DavMode.PUBLIC_LINK -> DavCredentials.PublicLink(
                    session.publicToken ?: throw IllegalStateException("Public-link session without a token"),
                    session.publicPassword,
                )
            }
            return GroupSync(dav, engine, session, creds)
        }
    }

    /** Out-of-order guard scope: this group AND its current MLS epoch (see SecureStore.saveLastPublishedTs). */
    private fun publishScope() = "${session.groupId}@${engine.epoch}"

    /**
     * Encrypts (MLS) and publishes the member's current position in the group's shared folder.
     * Revised ADR 15: the shared folder only receives the LATEST position (pos/<memberId>.bin,
     * rewritten at each send) — the full history stays in the account's private folder
     * (see [SoloSync]); [includeHistory] is only used to repair old groups.
     */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String, includeHistory: Boolean = false, currentGeojson: String = geojson) {
        // A1-7: nothing is sent to a group the user has not agreed to share with.
        if (!SecureStore.isGroupSharingEnabled(context, session.groupId)) {
            LogFile.log(TAG, "position not sent: sharing with this group is off")
            return
        }
        // Serialize with the daemon/manual publishes: no racing PUTs on pos/ or hist/.
        PublishSerializer.lock.lock()
        try {
            val root = session.webdavBase
            // Stamp the publisher's account hash so receivers can show one dot per user
            // even when several devices (per-device memberIds) publish under one account.
            val stampedCurrent = stampLoginHash(currentGeojson)
            // Local cache of our own position/trace in plaintext: after an MLS state restore,
            // we can no longer decrypt our own blobs (transient sentKeys on the lib side).
            SecureStore.saveOwnLastPosition(context, stampedCurrent)
            // The RAW point was already written once by the caller when it was measured
            // (A0-2: one write per point; queued points were written when captured).
            val blob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(stampedCurrent, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))
            val histBlob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(geojson, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))

            // Current position: one file per member, rewritten at each send — but never
            // out of order: skip the PUT when the point is not newer than the last published one.
            val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(stampedCurrent)
            if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context, publishScope())) {
                LogFile.log(TAG, "pos/ not re-published: point not newer than the last published one")
            } else {
                dav.put("$root/pos/${session.memberId}.bin", blob, creds)
                if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs, publishScope())
            }

            if (includeHistory) {
                // Day's history: array of MLS blobs (base64), rewritten (conflict-tolerant append).
                // The JSON envelope only contains ciphertexts — no plaintext content server-side.
                val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .format(Date())
                val histUrl = "$root/hist/$day/${session.memberId}.bin"
                dav.mkcol("$root/hist/$day", creds) // 405 = already exists; PUT requires the parent (otherwise 409)
                appendHistPoint(
                    dav, histUrl, creds,
                    Base64.encodeToString(histBlob, Base64.NO_WRAP),
                    TAG, SecureStore.loadHistAppendMaxAttempts(context),
                )
            }
            LogFile.log(TAG, "current position published in pos/ (shared folder)")
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * A1-12 fixed-schedule slot: ALWAYS rewrites pos/<me>.bin with the current position (even
     * unchanged), so the write pattern does not depend on movement.
     */
    @Throws(Exception::class)
    fun publishSlot(context: Context, current: String) {
        if (!SecureStore.isGroupSharingEnabled(context, session.groupId)) return
        PublishSerializer.lock.lock()
        try {
            val stamped = StatusPublisher.stampStatus(context, stampLoginHash(current)) // F10: optional hopmap_status property
            val blob = engine.encryptApplicationMessage(
                io.github.vipemee.hopmap.util.Padding.padJson(stamped, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8),
            )
            dav.put("${session.webdavBase}/pos/${session.memberId}.bin", blob, creds)
            val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(stamped)
            if (tsMs > SecureStore.loadLastPublishedTs(context, publishScope())) SecureStore.saveLastPublishedTs(context, tsMs, publishScope())
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /** F6: looks for watch requests of other members in `watch/` (docs/WATCH-REQUEST.md section 3). */
    fun checkWatch(
        context: Context, engine: MlsEngine, nowMs: Long, p: WatchRequest.Params, s: WatchRequest.State,
        etags: MutableMap<String, String>,
    ): WatchChecker.Result {
        if (!SecureStore.isGroupSharingEnabled(context, session.groupId)) return WatchChecker.Result(s, "sharing_off", false)
        return WatchChecker.checkGroup(dav, creds, session.webdavBase, engine, session.memberId, nowMs, p, s, etags)
    }

    /**
     * F6: this member asks the others for fast updates: one MLS message in `watch/<me>.bin`, renewed by the
     * caller about every 4 minutes while the map is open. Best effort, never throws.
     */
    fun requestWatch(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean = try {
        val last = SecureStore.loadWatchRequestLastTs(context)
        if (nowMs - last < SecureStore.loadWatchRequestRenewMs(context)) false else {
            val issued = maxOf(nowMs, last + 1)
            val body = WatchRequest.build(
                java.util.UUID.randomUUID().toString().replace("-", ""), issued,
                issued + SecureStore.loadWatchRequestLeaseMs(context), "member",
            )
            val blob = engine.encryptApplicationMessage(body.toByteArray(Charsets.UTF_8))
            dav.mkcol("${session.webdavBase}/${WatchChecker.GROUP_FOLDER}", creds)
            dav.put("${session.webdavBase}/${WatchChecker.GROUP_FOLDER}/${session.memberId}.bin", blob, creds)
            SecureStore.saveWatchRequestLastTs(context, issued)
            LogFile.log(TAG, "watch request written")
            true
        }
    } catch (e: Exception) {
        LogFile.log(TAG, "watch request failed: ${LogFile.brief(e)}")
        false
    }

    /** Adds the publisher's sha256(login) as a private property, so one user's several devices dedupe to one dot. */
    private fun stampLoginHash(geojson: String): String {
        val login = (creds as? DavCredentials.Account)?.login ?: return geojson
        return try {
            val o = JSONObject(geojson)
            val p = o.optJSONObject("properties") ?: JSONObject().also { o.put("properties", it) }
            p.put("_login_hash", io.github.vipemee.hopmap.mls.GroupRepository.memberHash(session.groupId, login))
            o.toString()
        } catch (e: Exception) {
            geojson
        }
    }

    /**
     * Heartbeat publish (stopped motion): re-PUTs pos/<memberId>.bin with a fresh
     * replaced_timestamp but the kept coordinates — no GPS fix, no new trace point.
     * Same out-of-order guard as [publishPosition] (the fresh replaced_timestamp passes it).
     */
    @Throws(Exception::class)
    fun publishHeartbeat(context: Context, stampedCurrentGeojson: String) {
        if (!SecureStore.isGroupSharingEnabled(context, session.groupId)) return
        PublishSerializer.lock.lock()
        try {
            val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(stampedCurrentGeojson)
            if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context, publishScope())) {
                LogFile.log(TAG, "heartbeat: not newer than the last published position, skipped")
                return
            }
            val blob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(stampedCurrentGeojson, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))
            dav.put("${session.webdavBase}/pos/${session.memberId}.bin", blob, creds)
            if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs, publishScope())
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * Removes our own shared position (sharing stopped): the group no longer sees a
     * stale point with an aging timestamp. Best effort — 404 (already gone) is fine.
     */
    fun deleteOwnPosition() {
        runCatching { dav.delete("${session.webdavBase}/pos/${session.memberId}.bin", creds) }
            .onSuccess { LogFile.log(TAG, "own shared position removed from pos/") }
            .onFailure { LogFile.log(TAG, "could not remove own pos/ file: ${LogFile.brief(it)}") }
    }

    /**
     * Reads config.bin (MLS-encrypted): group name, retention and members. Refused unless written
     * by the group creator ([knownCreator] = the creator from the locally cached config, if any).
     */
    @Throws(Exception::class)
    fun readConfig(knownCreator: String? = null): GroupConfig {
        val blob = dav.get("${session.webdavBase}/config.bin", creds)
        return io.github.vipemee.hopmap.mls.GroupRepository.decryptConfig(engine, blob, knownCreator)
    }

    /**
     * Downloads and decrypts (MLS) the members' positions, applies the relayed MLS messages
     * (mls/), returns the positions as a GeoJSON JSONArray (Feature/Point).
     *
     * @param all if true, ignore the ETag cache and re-read all pos/ files (for the map);
     *   otherwise only download files modified since the last sync (periodic polling).
     *   Our own pos/ file may become unreadable after an MLS state restore (own
     *   sent keys transient on the lib side): in that case, fallback to the last locally cached
     *   position when [all] is true.
     */
    @Throws(Exception::class)
    fun syncPositions(context: Context, all: Boolean = false): JSONArray {
        val root = session.webdavBase
        val etags = SecureStore.loadSyncEtags(context)
        val points = JSONArray()
        // Restart: bring back the decrypted positions (a position can only be decrypted once).
        if (positionCache.isEmpty()) positionCache.putAll(SecureStore.loadPositionCache(context))
        var cacheChanged = false
        val listed = mutableSetOf<String>()

        for (e in dav.list("$root/pos", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            listed += e.href
            val known = if (all) null else etags[e.href]
            if (known != null && known == e.etag) continue // unchanged since the last sync
            if (all && !e.etag.isNullOrEmpty()) {
                val cached = positionCache[e.href]
                if (cached != null && cached.first == e.etag) {
                    points.put(JSONObject(cached.second))
                    continue
                }
            }
            val fileMember = e.href.substringAfterLast('/').removeSuffix(".bin")
            try {
                val blob = dav.get(e.href, creds)
                val dec = engine.decryptWithSender(blob)
                // A1-3: anyone in the group can write any pos/<x>.bin; only the MLS sender proves
                // who wrote it. A position is accepted only from the member the file is named after.
                if (dec.senderId == null || !dec.senderId.equals(fileMember, ignoreCase = true)) {
                    etags[e.href] = e.etag ?: "" // do not re-download the forged file every cycle
                    LogFile.log(TAG, "position REFUSED (${fileMember.take(8)}…): written by another member")
                    continue
                }
                val point = JSONObject(String(dec.content, Charsets.UTF_8)).apply { remove(io.github.vipemee.hopmap.util.Padding.FIELD) }
                // Verified author, overriding anything the sender put there itself.
                point.optJSONObject("properties")?.put("_sender", dec.senderId)
                points.put(point)
                etags[e.href] = e.etag ?: ""
                if (!e.etag.isNullOrEmpty()) {
                    positionCache[e.href] = e.etag to point.toString()
                    cacheChanged = true
                }
            } catch (ex: Exception) {
                val replayed = positionCache[e.href]
                if (replayed != null && fileMember != session.memberId) {
                    // The MLS key of this file was already used (another sync read it first, or the
                    // app restarted): the decrypted point is in the cache — use it, never drop it.
                    points.put(JSONObject(replayed.second))
                    etags[e.href] = e.etag ?: ""
                    LogFile.log(TAG, "position of ${fileMember.take(8)}… served from the cache (already decrypted)")
                } else if (all && fileMember == session.memberId) {
                    // Our own position, unreadable after a restore: local cache.
                    SecureStore.loadOwnLastPosition(context)?.let {
                        points.put(JSONObject(it))
                        LogFile.log(TAG, "own position served from the local cache")
                    }
                } else {
                    LogFile.log(TAG, "position ignored (${e.href.substringAfterLast('/')}): ${LogFile.brief(ex)}")
                }
            }
        }

        // Relayed MLS messages (Commit/Proposal/Welcome from other members).
        for (e in dav.list("$root/mls", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val key = "mls:" + e.href
            if (etags[key] != null && etags[key] == e.etag) continue
            try {
                engine.processRelayedMessage(dav.get(e.href, creds))
                etags[key] = e.etag ?: ""
            } catch (ex: Exception) {
                LogFile.log(TAG, "non-applicable MLS message ignored: ${LogFile.brief(ex)}")
            }
        }

        SecureStore.saveSyncEtags(context, etags)
        // Forget cached positions of files that no longer exist in this group's pos/.
        val prefix = "$root/pos/"
        if (positionCache.keys.removeAll { it.startsWith(prefix) && it !in listed }) cacheChanged = true
        if (cacheChanged) SecureStore.savePositionCache(context, positionCache)
        return points
    }

    /**
     * Cooperative history purge (ADR 9, no server-side purge in MVP): deletes
     * hist/YYYY-MM-DD/ folders whose day is entirely older than the
     * group retention (retentionDays = 0 → unlimited, nothing to purge).
     */
    @Throws(Exception::class)
    fun purgeRetention() {
        if (session.retentionDays <= 0) return
        val root = session.webdavBase
        val cutoff = System.currentTimeMillis() - session.retentionDays * 24L * 60 * 60 * 1000
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        // ADR 15 revised: the group folder has NO hist/ — a 404 here just means "nothing to purge".
        val days = try {
            dav.list("$root/hist", creds)
        } catch (e: Exception) {
            if (e.message?.contains("404") == true) return
            throw e
        }
        for (e in days) {
            if (!e.isCollection) continue
            val day = e.href.substringAfterLast('/', "").removeSuffix("/")
            val dayStart = try {
                sdf.parse(day)?.time
            } catch (_: Exception) {
                null
            }
            if (dayStart != null && dayStart < cutoff) {
                for (f in dav.list(e.href, creds)) {
                    if (!f.isCollection) dav.delete(f.href, creds)
                }
                dav.delete(e.href, creds)
                LogFile.log(TAG, "hist/$day purged (retention ${session.retentionDays} d)")
            }
        }
    }
}
