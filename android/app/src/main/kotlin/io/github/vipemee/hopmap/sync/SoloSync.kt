package io.github.vipemee.hopmap.sync

import android.content.Context
import android.util.Base64
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.GroupConfig
import io.github.vipemee.hopmap.mls.GroupRepository
import io.github.vipemee.hopmap.mls.GroupRole
import io.github.vipemee.hopmap.mls.MemberInfo
import io.github.vipemee.hopmap.mls.MlsEngine
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.mls.MlsKmpEngine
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
 * Solo mode (ADR 15): the user with a Murena account records their own trace
 * in their own WebDAV space, without a group or public link:
 *
 * ```
 * HopMap/solo/
 * ├── config.bin                encrypted config (MLS application message of the solo group)
 * ├── pos.bin                   current position (encrypted MLS message, rewritten at each send)
 * └── hist/YYYY-MM-DD.bin       day's history (JSON array of base64 MLS blobs, rewritten)
 * ```
 *
 * Zero knowledge preserved: the encryption is that of a single-member MLS group
 * (created locally via [MlsKmpEngine.createGroup], state persisted separately in
 * [SecureStore.saveSoloMlsState] via [MlsEngines.soloEngine]). The Murena server cannot
 * read anything.
 */
class SoloSync private constructor(
    private val dav: WebDavClient,
    private val engine: MlsEngine,
    private val creds: DavCredentials.Account,
    private val root: String,
) {

    companion object {

        private const val TAG = "SoloSync"
        const val SOLO_FOLDER = "solo"
        const val VIEWER_DELTA_FOLDER = "viewer-delta"

        /** Per solo folder: when config.bin was last verified in this process (see [prepare]). */
        private val configChecked = java.util.concurrent.ConcurrentHashMap<String, Long>()

        /**
         * Dossier privé d'un appareil : HopMap/solo/<memberId>/ — un sous-dossier par appareil
         * pour éviter les 423 (Locked) quand plusieurs téléphones partagent le même compte
         * Murena et écriraient sinon le même pos.bin.
         */
        fun soloBase(webdavBase: String, memberId: String): String =
            webdavBase.trimEnd('/') + "/${GroupRepository.ROOT_FOLDER}/$SOLO_FOLDER/$memberId"

        private fun dayStamp(): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())

        /**
         * Prepares solo mode for a Murena account: restores the persisted solo MLS state, or
         * creates the solo group (epoch 0) + the WebDAV tree + encrypted config.bin.
         * Returns a ready-to-publish/read [SoloSync]. The solo engine is also exposed via
         * [MlsEngines.soloEngine].
         */
        @Throws(Exception::class)
        fun prepare(
            context: Context,
            dav: WebDavClient,
            account: MurenaClient.AppCredentials,
            webdavBase: String,
            memberId: String,
        ): SoloSync {

            val creds = DavCredentials.Account(account.loginName, account.appPassword)
            val root = soloBase(webdavBase, memberId)

            // ONE initialisation of the solo engine (HopMapApp's init thread and this method
            // used to race and could each assign MlsEngines.soloEngine).
            val engine: MlsEngine = synchronized(MlsEngines.soloInitLock) {
                MlsEngines.soloEngine ?: run {
                    val fresh = MlsEngines.newSoloEngine(context)
                    SecureStore.loadSoloMlsState(context)?.let { state ->
                        try {
                            fresh.importState(state)
                            LogFile.log(TAG, "solo MLS state restored (group ${fresh.groupId?.take(8)}…)")
                        } catch (e: Exception) {
                            LogFile.log(TAG, "solo MLS state unreadable: ${LogFile.brief(e)}")
                        }
                    }
                    MlsEngines.soloEngine = fresh
                    fresh
                }
            }

            // The local MLS state is the source of truth for "the solo group exists". config.bin
            // is NOT a valid probe: MLS cannot decrypt one's own messages after a restart (sender
            // keys are deleted after use), so "undecryptable" happened after every restart and
            // the group was recreated, orphaning the earlier history (A0-4).
            if (engine.groupId != null) {
                // F9-1: the probe is a GET of config.bin; once per few hours is enough (it used to
                // run at every upload, map refresh and heartbeat).
                val nowMs = System.currentTimeMillis()
                val lastCheck = configChecked[root] ?: 0L
                if (nowMs - lastCheck < SecureStore.loadConfigCheckIntervalMs(context)) {
                    return SoloSync(dav, engine, creds, root)
                }
                val configMissing = try {
                    dav.get("$root/config.bin", creds)
                    false
                } catch (e: WebDavClient.NotFoundException) {
                    true
                } catch (e: Exception) {
                    false // transient error: never treat as missing
                }
                if (configMissing) {
                    // Folder deleted server-side ("delete all my trace"): re-create the tree and
                    // config for the SAME group — the local state and its keys stay valid.
                    dav.mkcol(GroupRepository.rootBase(webdavBase), creds)
                    dav.mkcol(webdavBase.trimEnd('/') + "/${GroupRepository.ROOT_FOLDER}/$SOLO_FOLDER", creds)
                    dav.mkcol(root, creds)
                    dav.mkcol("$root/hist", creds)
                    val now = GroupRepository.isoNow()
                    val config = GroupConfig(
                        groupId = engine.groupId!!,
                        name = "solo",
                        retentionDays = SecureStore.loadUserRetentionDays(context),
                        createdBy = memberId,
                        createdAt = now,
                        members = listOf(MemberInfo(memberId, null, GroupRole.ADMIN.name, now)),
                    )
                    dav.put("$root/config.bin", engine.encryptApplicationMessage(config.toJson().toByteArray(Charsets.UTF_8)), creds)
                    LogFile.log(TAG, "solo config.bin re-published for the existing group")
                }
                configChecked[root] = nowMs
                return SoloSync(dav, engine, creds, root)
            }
            run {
                // No local solo state at all: create the solo MLS group (local first) + tree + encrypted config.
                LogFile.log(TAG, "no solo MLS state: creating the solo group")
                val groupId = GroupRepository.newId()
                val created = engine.createGroup(groupId, memberId)
                dav.mkcol(GroupRepository.rootBase(webdavBase), creds) // 405 = already exists
                dav.mkcol(webdavBase.trimEnd('/') + "/${GroupRepository.ROOT_FOLDER}/$SOLO_FOLDER", creds) // parent solo/
                dav.mkcol(root, creds)
                dav.mkcol("$root/hist", creds)
                val now = GroupRepository.isoNow()
                val retention = SecureStore.loadUserRetentionDays(context)
                val config = GroupConfig(
                    groupId = groupId,
                    name = "solo",
                    retentionDays = retention,
                    createdBy = memberId,
                    createdAt = now,
                    members = listOf(MemberInfo(memberId, null, GroupRole.ADMIN.name, now)),
                )
                dav.put(
                    "$root/config.bin",
                    engine.encryptApplicationMessage(config.toJson().toByteArray(Charsets.UTF_8)),
                    creds,
                )
                SecureStore.saveSoloMlsState(context, engine.exportState())
                LogFile.log(TAG, "solo group created on WebDAV (HopMap/$SOLO_FOLDER/)")
            }
            return SoloSync(dav, engine, creds, root)
        }
    }

    /**
     * Encrypts (MLS) and publishes the current position + the day's history.
     * [geojson] = new point (always appended to the history) ;
     * [currentGeojson] = position shown as current (pos.bin) — may be a previous, more
     * accurate point (see [io.github.vipemee.hopmap.location.PositionPolicy]).
     */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String, currentGeojson: String = geojson) {

        // Local cache of our own trace in plaintext: after an MLS state restore,
        // we can no longer decrypt our own blobs (transient sentKeys on the lib side).
        // Serialize with the daemon/group publishes: no racing PUTs on pos.bin or hist/.
        PublishSerializer.lock.lock()
        try {
        SecureStore.saveOwnLastPosition(context, currentGeojson)
        // The RAW point was already written once by the caller when it was measured
        // (A0-2: one write per point; queued points were written when captured).
        val currentBlob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(currentGeojson, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))
        val histBlob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(geojson, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))

        // Never publish out of order: skip the PUT when the point is not newer than the last published one.
        val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(currentGeojson)
        if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context)) {
            LogFile.log(TAG, "pos.bin not re-published: point not newer than the last published one")
        } else {
            dav.put("$root/pos.bin", currentBlob, creds)
            if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs)
        }

        // hist/ directly contains a <day>.bin file (no day subfolder in solo mode); conflict-tolerant append.
        writeHist(context, listOf(Base64.encodeToString(histBlob, Base64.NO_WRAP)))

        LogFile.log(TAG, "solo position published (pos.bin + hist, layout ${SecureStore.loadHistLayout(context)})")
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * History write, by the layout setting (docs/UPLOAD-LAYOUT.md). Layout 1: read-modify-write of the
     * day file (A0-9 safe: only a real 404 means empty, If-Match). Layout 2: ONE small create-only
     * batch file per call. The caller holds [PublishSerializer.lock].
     */
    private fun writeHist(context: Context, blobs: List<String>) {
        if (blobs.isEmpty()) return
        if (SecureStore.loadHistLayout(context) == 2) {
            val rel = putHistBatch(dav, "$root/hist", creds, blobs, System.currentTimeMillis(), TAG)
            LogFile.log(TAG, "hist batch written ($rel, ${blobs.size} point(s))")
        } else {
            appendHistPoints(dav, "$root/hist/${dayStamp()}.bin", creds, blobs, TAG, SecureStore.loadHistAppendMaxAttempts(context))
        }
    }

    /** Points grouped by their own UTC day: one append per day file (layout 1), or batches of at most the batch cap (layout 2). */
    private fun writeHistByDay(context: Context, byDay: Map<String, List<String>>) {
        if (SecureStore.loadHistLayout(context) == 2) {
            val cap = SecureStore.loadFixedUploadBatchMax(context).coerceAtLeast(1)
            byDay.values.flatten().chunked(cap).forEach { writeHist(context, it) }
        } else {
            for ((day, blobs) in byDay) {
                appendHistPoints(dav, "$root/hist/$day.bin", creds, blobs, TAG, SecureStore.loadHistAppendMaxAttempts(context))
            }
        }
    }

    /**
     * A1-12 fixed-schedule slot: the queued points go to their day files in ONE append per day,
     * and pos.bin is ALWAYS rewritten (even unchanged), so every slot looks the same to the
     * server whether the user moved or not.
     */
    @Throws(Exception::class)
    fun publishSlot(context: Context, pending: List<String>, current: String?) {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val bucket = SecureStore.loadPadBucketPosition(context)
        PublishSerializer.lock.lock()
        try {
            val byDay = sortedMapOf<String, MutableList<String>>()
            for (g in pending) {
                val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(g)
                val day = if (tsMs > 0) sdf.format(Date(tsMs)) else dayStamp()
                val blob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(g, bucket).toByteArray(Charsets.UTF_8))
                byDay.getOrPut(day) { mutableListOf() }.add(Base64.encodeToString(blob, Base64.NO_WRAP))
            }
            writeHistByDay(context, byDay)
            // F9-1 + F9-5: pos.bin = the latest definitive position, written only when it is newer than
            // the last published one (an unchanged position is not re-uploaded).
            if (current != null) {
                val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(current)
                if (UploadSchedule.positionIsNewer(tsMs, SecureStore.loadLastPublishedTs(context))) {
                    val blob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(current, bucket).toByteArray(Charsets.UTF_8))
                    dav.put("$root/pos.bin", blob, creds)
                    SecureStore.saveLastPublishedTs(context, tsMs)
                } else {
                    LogFile.log(TAG, "pos.bin not re-published: point not newer than the last published one")
                }
            }
            LogFile.log(TAG, "solo slot published (${pending.size} queued point(s))")
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * Heartbeat publish (stopped motion): re-PUTs pos.bin with a fresh replaced_timestamp
     * but the kept coordinates — no GPS fix, no new trace point. Same out-of-order guard
     * as [publishPosition].
     */
    @Throws(Exception::class)
    fun publishHeartbeat(context: Context, stampedCurrentGeojson: String) {
        PublishSerializer.lock.lock()
        try {
            val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(stampedCurrentGeojson)
            if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context)) {
                LogFile.log(TAG, "heartbeat: not newer than the last published position, skipped")
                return
            }
            val blob = engine.encryptApplicationMessage(io.github.vipemee.hopmap.util.Padding.padJson(stampedCurrentGeojson, SecureStore.loadPadBucketPosition(context)).toByteArray(Charsets.UTF_8))
            dav.put("$root/pos.bin", blob, creds)
            if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs)
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * Backs up the locally recorded trace (local-first mode, no account) to the private
     * folder HopMap/solo/ once a Murena account exists. The LOCAL cache is kept untouched:
     * Murena is a backup copy, never the primary store. Returns the number of points copied.
     */
    @Throws(Exception::class)
    fun backupLocalTrace(context: Context): Int {
        val local = SecureStore.loadOwnTrace(context)
        // Grouped by the point's OWN UTC day, one batched append per day file (it used to be a
        // full publishPosition per point: GET+PUT of the whole day file each time — quadratic —
        // and every old point landed in TODAY's file).
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val byDay = sortedMapOf<String, MutableList<String>>()
        var n = 0
        PublishSerializer.lock.lock()
        try {
            for (i in 0 until local.length()) {
                val f = local.optJSONObject(i) ?: continue
                if (f.isNull("geometry")) continue // trace event, not a position
                // F9-3: never upload a rejected, provisional or coarse point (traces older than F2 may hold some).
                if (!UploadEnvelope.uploadable(f, SecureStore.loadMaxAccuracyM(context).toDouble())) continue
                val tsMs = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(f.toString())
                val day = if (tsMs > 0) sdf.format(Date(tsMs)) else dayStamp()
                val blob = engine.encryptApplicationMessage(f.toString().toByteArray(Charsets.UTF_8))
                byDay.getOrPut(day) { mutableListOf() }.add(Base64.encodeToString(blob, Base64.NO_WRAP))
                n++
            }
            writeHistByDay(context, byDay)
        } finally {
            PublishSerializer.lock.unlock()
        }
        LogFile.log(TAG, "local trace backed up to HopMap/solo/: $n point(s) (local cache kept)")
        return n
    }

    /** Current position (decrypted pos.bin); fallback to the local cache if unreadable. */
    fun readCurrentPosition(context: Context): JSONObject? {
        return try {
            val blob = dav.get("$root/pos.bin", creds)
            JSONObject(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8)).apply { remove(io.github.vipemee.hopmap.util.Padding.FIELD) }
        } catch (e: Exception) {
            SecureStore.loadOwnLastPosition(context)?.let { JSONObject(it) }
        }
    }

    /**
     * Full trace: hist/ points (days ≤ maxDays, 0 = unlimited) decrypted server-side
     * + pos.bin + **local plaintext cache** (our own blobs become unreadable after a
     * state restore — transient sentKeys — so the local trace is the reliable source
     * for points published by this device). Merged by timestamp, sorted, as a GeoJSON JSONArray.
     */
    @Throws(Exception::class)
    fun readTrace(context: Context, maxDays: Int = 0): JSONArray {

        val cutoff = if (maxDays > 0) {
            System.currentTimeMillis() - maxDays * 24L * 60 * 60 * 1000
        } else {
            0L
        }
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val byTs = sortedMapOf<String, JSONObject>()

        fun add(feature: JSONObject) {
            val ts = feature.optJSONObject("properties")?.optString("timestamp", "") ?: ""
            if (ts.isNotEmpty()) byTs[ts] = feature
        }

        // 1. Local plaintext cache (always readable).
        val local = SecureStore.loadOwnTrace(context)
        for (i in 0 until local.length()) {
            val f = local.optJSONObject(i) ?: continue
            val ts = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""
            val t = try {
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                    .apply { timeZone = TimeZone.getTimeZone("UTC") }
                    .parse(ts)?.time
            } catch (_: Exception) {
                null
            }
            if (t != null && cutoff > 0 && t < cutoff) continue
            add(f)
        }

        // 2. Decryptable server points (published before the state restore, or another device).
        // Both layouts (docs/UPLOAD-LAYOUT.md): legacy day files and layout-2 batch files; points are
        // keyed by timestamp, so a day present in both layouts merges without duplicates.
        for (href in listHistFiles(dav, "$root/hist", creds, cutoff)) {
            val day = href.substringAfterLast('/').removeSuffix(".bin")
            try {
                val dayFile = JSONObject(String(dav.get(href, creds), Charsets.UTF_8))
                val points = dayFile.optJSONArray("points") ?: continue
                for (i in 0 until points.length()) {
                    try {
                        val blob = Base64.decode(points.getString(i), Base64.NO_WRAP)
                        add(JSONObject(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8)).apply { remove(io.github.vipemee.hopmap.util.Padding.FIELD) })
                    } catch (ex: Exception) {
                        // Point published by us after a state restore: already in the
                        // local cache, skipped here.
                        LogFile.log(TAG, "undecryptable hist/$day point (local cache used): ${LogFile.brief(ex)}")
                    }
                }
            } catch (ex: Exception) {
                LogFile.log(TAG, "hist/$day unreadable: ${LogFile.brief(ex)}")
            }
        }
        readCurrentPosition(context)?.let { add(it) }

        return JSONArray(byTs.values.toList())
    }

    /**
     * Publishes the sealed personal trace (`keystore.sealed`): the plaintext trace (GeoJSON,
     * local cache — reliable source because our own MLS blobs become unreadable again after
     * a state restore) encrypted with the user's passphrase
     * (see [io.github.vipemee.hopmap.mls.SealedKey]). The local webapp (PC) decrypts it in the
     * browser with the same passphrase — Nextcloud E2E model: the server only sees
     * ciphertext. JSON envelope: { v, kind: "hopmap-trace", exportedAt, features: [...] }.
     */
    @Throws(Exception::class)
    fun publishSealedTrace(context: Context, passphrase: String) =
        publishSealedTraceAs(context, passphrase, "keystore.sealed")

    /**
     * Same sealed envelope, written to [fileName] instead of keystore.sealed — used by the
     * desktop-pairing flow to publish a viewer copy (keystore.sealed.viewer) sealed with a
     * fresh pairing passphrase, leaving the phone's original keystore.sealed untouched.
     */
    fun publishSealedTraceAs(context: Context, passphrase: String, fileName: String, baseId: String? = null): String {
        // F9-3: ONLY the filtered trace leaves the phone (accepted points + the displayed current
        // position). The raw trace stays on the phone; the envelope has no "raw" key at all.
        val filtered = UploadEnvelope.filtered(
            SecureStore.loadOwnTrace(context),
            SecureStore.loadOwnLastPosition(context)?.let { runCatching { JSONObject(it) }.getOrNull() },
            SecureStore.loadMaxAccuracyM(context).toDouble(),
        )
        val envelope = UploadEnvelope.base(filtered, GroupRepository.isoNow(), baseId)
        check(!UploadEnvelope.containsRaw(envelope)) { "a raw trace must never be uploaded" }
        val sealed = io.github.vipemee.hopmap.mls.SealedKey.seal(io.github.vipemee.hopmap.util.Padding.padJson(envelope.toString(), SecureStore.loadPadBucketTrace(context)).toByteArray(Charsets.UTF_8), passphrase)
        dav.put("$root/$fileName", sealed, creds)
        LogFile.log(TAG, "$fileName published (${sealed.size} bytes, filtered=${filtered.length()}, no raw)")
        return newestTs(filtered)
    }

    private fun newestTs(arr: JSONArray): String {
        var m = ""
        for (i in 0 until arr.length()) {
            val ts = arr.optJSONObject(i)?.optJSONObject("properties")?.optString("timestamp", "") ?: ""
            if (ts > m) m = ts
        }
        return m
    }

    /**
     * F9-4: one delta file of the viewer copy (docs/UPLOAD-LAYOUT.md section 5): the filtered points
     * strictly after [afterTs] (ISO timestamp), sealed with the same passphrase, created once as
     * `viewer-delta/<baseId>-<seq 6 digits>.sealed` (If-None-Match, never rewritten). Returns the
     * newest timestamp now covered, or null when there is nothing new (no request is made).
     */
    @Throws(Exception::class)
    fun publishViewerDelta(context: Context, passphrase: String, baseId: String, seq: Long, afterTs: String): String? {
        val filtered = UploadEnvelope.filtered(
            SecureStore.loadOwnTrace(context),
            SecureStore.loadOwnLastPosition(context)?.let { runCatching { JSONObject(it) }.getOrNull() },
            SecureStore.loadMaxAccuracyM(context).toDouble(),
            afterTs,
        )
        if (filtered.length() == 0) return null
        val envelope = UploadEnvelope.delta(filtered, GroupRepository.isoNow(), baseId, seq)
        check(!UploadEnvelope.containsRaw(envelope)) { "a raw trace must never be uploaded" }
        val sealed = io.github.vipemee.hopmap.mls.SealedKey.seal(io.github.vipemee.hopmap.util.Padding.padJson(envelope.toString(), SecureStore.loadPadBucketTrace(context)).toByteArray(Charsets.UTF_8), passphrase)
        val url = "$root/$VIEWER_DELTA_FOLDER/$baseId-${"%06d".format(seq)}.sealed"
        try {
            dav.putConditional(url, sealed, creds, ifMatch = null)
        } catch (e: WebDavClient.ConflictException) {
            dav.mkcol("$root/$VIEWER_DELTA_FOLDER", creds)
            dav.putConditional(url, sealed, creds, ifMatch = null)
        }
        LogFile.log(TAG, "viewer delta $seq published (${sealed.size} bytes, ${filtered.length()} point(s))")
        return newestTs(filtered)
    }

    /** Deletes the delta files of bases other than [keepBaseId] (best effort, after a new base was written). */
    fun purgeOldViewerDeltas(keepBaseId: String?) {
        runCatching {
            for (e in dav.list("$root/$VIEWER_DELTA_FOLDER", creds)) {
                if (e.isCollection) continue
                val name = e.href.substringAfterLast('/')
                if (name.endsWith(".sealed") && (keepBaseId == null || !name.startsWith("$keepBaseId-"))) runCatching { dav.delete(e.href, creds) }
            }
        }
    }

    /**
     * Deletes the ENTIRE server-side solo trace (user-initiated "delete all my trace"):
     * pos.bin, keystore.sealed and the whole hist/ folder. The local cache is cleared
     * separately by the caller (SecureStore.clearOwnTrace).
     */
    @Throws(Exception::class)
    fun deleteAllServerSide() {
        runCatching { dav.delete("$root/pos.bin", creds) }
        runCatching { dav.delete("$root/keystore.sealed", creds) }
        // The desktop app's copy is the same trace: it must go too.
        runCatching { dav.delete("$root/${io.github.vipemee.hopmap.pairing.Pairing.VIEWER_SEALED_NAME}", creds) }
        runCatching { dav.delete("$root/status.sealed", creds) } // F10
        runCatching { dav.delete("$root/watch.req", creds) } // F6
        for (e in dav.list("$root/hist", creds)) {
            if (!e.isCollection) runCatching { dav.delete(e.href, creds) }
        }
        runCatching { dav.delete("$root/hist", creds) }
        runCatching { dav.delete("$root/$VIEWER_DELTA_FOLDER", creds) }
        LogFile.log(TAG, "server-side solo trace fully deleted (pos.bin, keystore.sealed[.viewer], hist/)")
    }

    /** Deletes one file of the solo folder (404 = already gone). */
    @Throws(Exception::class)
    fun deleteFile(name: String) {
        require(!name.contains('/')) { "file name only" }
        dav.delete("$root/$name", creds)
    }

    /** Cooperative purge of the solo history (ADR 9): deletes old hist/ files. */
    @Throws(Exception::class)
    fun purgeRetention(retentionDays: Int) {

        if (retentionDays <= 0) return
        val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60 * 60 * 1000
        // Both layouts: a legacy day file, or a layout-2 day folder (one DELETE removes its batches).
        for (e in dav.list("$root/hist", creds)) {
            val name = e.href.trimEnd('/').substringAfterLast('/')
            val dayStart = histDayOf(name) ?: continue
            if (dayStart < cutoff) {
                dav.delete(e.href, creds)
                LogFile.log(TAG, "hist/$name purged (retention ${retentionDays} d)")
            }
        }
    }
}
