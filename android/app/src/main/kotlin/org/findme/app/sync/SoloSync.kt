package org.findme.app.sync

import android.content.Context
import android.util.Base64
import org.findme.app.auth.MurenaClient
import org.findme.app.auth.SecureStore
import org.findme.app.mls.GroupConfig
import org.findme.app.mls.GroupRepository
import org.findme.app.mls.GroupRole
import org.findme.app.mls.MemberInfo
import org.findme.app.mls.MlsEngine
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.MlsKmpEngine
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient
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
 * FindMe/solo/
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

        /**
         * Dossier privé d'un appareil : FindMe/solo/<memberId>/ — un sous-dossier par appareil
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

            val engine: MlsEngine = MlsEngines.soloEngine ?: run {
                var fresh = MlsKmpEngine()
                SecureStore.loadSoloMlsState(context)?.let { state ->
                    try {
                        fresh.importState(state)
                        LogFile.log(TAG, "solo MLS state restored (group ${fresh.groupId?.take(8)}…)")
                    } catch (e: Exception) {
                        LogFile.log(TAG, "solo MLS state unreadable, recreating: ${e.message}")
                        fresh = MlsKmpEngine()
                    }
                }
                MlsEngines.soloEngine = fresh
                fresh
            }

            // Solo group already created? config.bin exists and is decryptable → nothing to do.
            val existing = try {
                val blob = dav.get("$root/config.bin", creds)
                GroupConfig.fromJson(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
            } catch (e: Exception) {
                null
            }
            if (existing == null) {
                // Creation of the solo MLS group (local first) + tree + encrypted config.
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
                LogFile.log(TAG, "solo group created on WebDAV (FindMe/$SOLO_FOLDER/)")
            }
            return SoloSync(dav, engine, creds, root)
        }
    }

    /**
     * Encrypts (MLS) and publishes the current position + the day's history.
     * [geojson] = new point (always appended to the history) ;
     * [currentGeojson] = position shown as current (pos.bin) — may be a previous, more
     * accurate point (see [org.findme.app.location.PositionPolicy]).
     */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String, currentGeojson: String = geojson) {

        // Local cache of our own trace in plaintext: after an MLS state restore,
        // we can no longer decrypt our own blobs (transient sentKeys on the lib side).
        // Serialize with the daemon/group publishes: no racing PUTs on pos.bin or hist/.
        PublishSerializer.lock.lock()
        try {
        SecureStore.saveOwnLastPosition(context, currentGeojson)
        // RAW trace only here — the FILTERED trace is written by the caller (service/map)
        // only when the point passes the PositionPolicy and becomes the displayed position.
        SecureStore.saveOwnTracePointRaw(context, geojson, SecureStore.loadUserRetentionDays(context))
        val currentBlob = engine.encryptApplicationMessage(currentGeojson.toByteArray(Charsets.UTF_8))
        val histBlob = engine.encryptApplicationMessage(geojson.toByteArray(Charsets.UTF_8))

        // Never publish out of order: skip the PUT when the point is not newer than the last published one.
        val tsMs = org.findme.app.location.PositionPolicy.timestampMs(currentGeojson)
        if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context)) {
            LogFile.log(TAG, "pos.bin not re-published: point not newer than the last published one")
        } else {
            dav.put("$root/pos.bin", currentBlob, creds)
            if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs)
        }

        // hist/ directly contains a <day>.bin file (no day subfolder in solo mode); conflict-tolerant append.
        val histUrl = "$root/hist/${dayStamp()}.bin"
        appendHistPoint(
            dav, histUrl, creds,
            Base64.encodeToString(histBlob, Base64.NO_WRAP),
            TAG, SecureStore.loadHistAppendMaxAttempts(context),
        )

        // Re-seals the trace for the PC webapp if the passphrase is remembered on this device
        // (otherwise keystore.sealed is only updated via Settings → manual export).
        runCatching {
            val pass = SecureStore.loadSealedKeyPassphrase(context)
            if (!pass.isNullOrEmpty()) publishSealedTrace(context, pass)
        }.onFailure { LogFile.log(TAG, "trace re-seal: ${it.message}") }

        LogFile.log(TAG, "solo position published (pos.bin + hist/${dayStamp()}.bin)")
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
            val tsMs = org.findme.app.location.PositionPolicy.timestampMs(stampedCurrentGeojson)
            if (tsMs > 0 && tsMs <= SecureStore.loadLastPublishedTs(context)) {
                LogFile.log(TAG, "heartbeat: not newer than the last published position, skipped")
                return
            }
            val blob = engine.encryptApplicationMessage(stampedCurrentGeojson.toByteArray(Charsets.UTF_8))
            dav.put("$root/pos.bin", blob, creds)
            if (tsMs > 0) SecureStore.saveLastPublishedTs(context, tsMs)
        } finally {
            PublishSerializer.lock.unlock()
        }
    }

    /**
     * Backs up the locally recorded trace (local-first mode, no account) to the private
     * folder FindMe/solo/ once a Murena account exists. The LOCAL cache is kept untouched:
     * Murena is a backup copy, never the primary store. Returns the number of points copied.
     */
    @Throws(Exception::class)
    fun backupLocalTrace(context: Context): Int {
        val local = SecureStore.loadOwnTrace(context)
        var n = 0
        for (i in 0 until local.length()) {
            val f = local.optJSONObject(i) ?: continue
            publishPosition(context, f.toString())
            n++
        }
        LogFile.log(TAG, "local trace backed up to FindMe/solo/: $n point(s) (local cache kept)")
        return n
    }

    /** Current position (decrypted pos.bin); fallback to the local cache if unreadable. */
    fun readCurrentPosition(context: Context): JSONObject? {
        return try {
            val blob = dav.get("$root/pos.bin", creds)
            JSONObject(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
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
        for (e in dav.list("$root/hist", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val day = e.href.substringAfterLast('/').removeSuffix(".bin")
            val dayStart = try {
                sdf.parse(day)?.time
            } catch (_: Exception) {
                null
            }
            if (dayStart != null && cutoff > 0 && dayStart < cutoff) continue
            try {
                val dayFile = JSONObject(String(dav.get(e.href, creds), Charsets.UTF_8))
                val points = dayFile.optJSONArray("points") ?: continue
                for (i in 0 until points.length()) {
                    try {
                        val blob = Base64.decode(points.getString(i), Base64.NO_WRAP)
                        add(JSONObject(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8)))
                    } catch (ex: Exception) {
                        // Point published by us after a state restore: already in the
                        // local cache, skipped here.
                        LogFile.log(TAG, "undecryptable hist/$day point (local cache used): ${ex.message}")
                    }
                }
            } catch (ex: Exception) {
                LogFile.log(TAG, "hist/$day unreadable: ${ex.message}")
            }
        }
        readCurrentPosition(context)?.let { add(it) }

        return JSONArray(byTs.values.toList())
    }

    /**
     * Publishes the sealed personal trace (`keystore.sealed`): the plaintext trace (GeoJSON,
     * local cache — reliable source because our own MLS blobs become unreadable again after
     * a state restore) encrypted with the user's passphrase
     * (see [org.findme.app.mls.SealedKey]). The local webapp (PC) decrypts it in the
     * browser with the same passphrase — Nextcloud E2E model: the server only sees
     * ciphertext. JSON envelope: { v, kind: "findme-trace", exportedAt, features: [...] }.
     */
    @Throws(Exception::class)
    fun publishSealedTrace(context: Context, passphrase: String) =
        publishSealedTraceAs(context, passphrase, "keystore.sealed")

    /**
     * Same sealed envelope, written to [fileName] instead of keystore.sealed — used by the
     * desktop-pairing flow to publish a viewer copy (keystore.sealed.viewer) sealed with a
     * fresh pairing passphrase, leaving the phone's original keystore.sealed untouched.
     */
    fun publishSealedTraceAs(context: Context, passphrase: String, fileName: String) {
        fun byTs(loader: () -> JSONArray): JSONArray {
            val map = sortedMapOf<String, JSONObject>()
            val trace = loader()
            for (i in 0 until trace.length()) {
                val f = trace.optJSONObject(i) ?: continue
                val ts = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""
                if (ts.isNotEmpty()) map[ts] = f
            }
            return JSONArray(map.values.toList())
        }
        // v2 envelope: BOTH histories — "filtered" (displayed trace, PositionPolicy applied)
        // and "raw" (every measurement). The current position is folded into "filtered".
        val filtered = byTs { SecureStore.loadOwnTrace(context) }.also { arr ->
            SecureStore.loadOwnLastPosition(context)?.let {
                runCatching { JSONObject(it) }.getOrNull()?.let { f ->
                    val ts = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""
                    if (ts.isNotEmpty()) {
                        val map = sortedMapOf<String, JSONObject>()
                        for (i in 0 until arr.length()) {
                            val e = arr.optJSONObject(i) ?: continue
                            val ets = e.optJSONObject("properties")?.optString("timestamp", "") ?: ""
                            if (ets.isNotEmpty()) map[ets] = e
                        }
                        map[ts] = f
                        while (arr.length() > 0) arr.remove(0)
                        for (v in map.values) arr.put(v)
                    }
                }
            }
        }
        val raw = byTs { SecureStore.loadOwnTraceRaw(context) }
        val envelope = JSONObject()
            .put("v", 2)
            .put("kind", "findme-trace")
            .put("exportedAt", GroupRepository.isoNow())
            .put("filtered", filtered)
            .put("raw", raw)
        val sealed = org.findme.app.mls.SealedKey.seal(envelope.toString().toByteArray(Charsets.UTF_8), passphrase)
        dav.put("$root/$fileName", sealed, creds)
        LogFile.log(TAG, "$fileName published (${sealed.size} bytes, filtered=${filtered.length()}, raw=${raw.length()})")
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
        for (e in dav.list("$root/hist", creds)) {
            if (!e.isCollection) runCatching { dav.delete(e.href, creds) }
        }
        runCatching { dav.delete("$root/hist", creds) }
        LogFile.log(TAG, "server-side solo trace fully deleted (pos.bin, keystore.sealed, hist/)")
    }

    /** Cooperative purge of the solo history (ADR 9): deletes old hist/ files. */
    @Throws(Exception::class)
    fun purgeRetention(retentionDays: Int) {

        if (retentionDays <= 0) return
        val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60 * 60 * 1000
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        for (e in dav.list("$root/hist", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val day = e.href.substringAfterLast('/').removeSuffix(".bin")
            val dayStart = try {
                sdf.parse(day)?.time
            } catch (_: Exception) {
                null
            }
            if (dayStart != null && dayStart < cutoff) {
                dav.delete(e.href, creds)
                LogFile.log(TAG, "hist/$day purged (retention ${retentionDays} d)")
            }
        }
    }
}
