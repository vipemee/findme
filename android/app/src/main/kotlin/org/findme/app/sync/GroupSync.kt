package org.findme.app.sync

import android.content.Context
import android.util.Base64
import org.findme.app.auth.MurenaClient
import org.findme.app.auth.SecureStore
import org.findme.app.mls.DavMode
import org.findme.app.mls.GroupConfig
import org.findme.app.mls.GroupSession
import org.findme.app.mls.MlsEngine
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

    /**
     * Encrypts (MLS) and publishes the member's current position in the group's shared folder.
     * Revised ADR 15: the shared folder only receives the LATEST position (pos/<memberId>.bin,
     * rewritten at each send) — the full history stays in the account's private folder
     * (see [SoloSync]); [includeHistory] is only used to repair old groups.
     */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String, includeHistory: Boolean = false, currentGeojson: String = geojson) {
        val root = session.webdavBase
        // Local cache of our own position/trace in plaintext: after an MLS state restore,
        // we can no longer decrypt our own blobs (transient sentKeys on the lib side).
        SecureStore.saveOwnLastPosition(context, currentGeojson)
        // RAW trace only here — the FILTERED trace is written by the caller (service/map)
        // only when the point passes the PositionPolicy and becomes the displayed position.
        SecureStore.saveOwnTracePointRaw(context, geojson, SecureStore.loadUserRetentionDays(context))
        val blob = engine.encryptApplicationMessage(currentGeojson.toByteArray(Charsets.UTF_8))
        val histBlob = engine.encryptApplicationMessage(geojson.toByteArray(Charsets.UTF_8))

        // Current position: one file per member, rewritten at each send.
        dav.put("$root/pos/${session.memberId}.bin", blob, creds)

        if (includeHistory) {
            // Day's history: array of MLS blobs (base64), rewritten. The JSON envelope only
            // contains ciphertexts — no plaintext content server-side.
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())
            val histUrl = "$root/hist/$day/${session.memberId}.bin"
            dav.mkcol("$root/hist/$day", creds) // 405 = already exists; PUT requires the parent (otherwise 409)
            val points = try {
                val existing = dav.get(histUrl, creds)
                JSONObject(String(existing, Charsets.UTF_8)).optJSONArray("points") ?: JSONArray()
            } catch (e: Exception) {
                JSONArray() // 404 = first position of the day
            }
            points.put(Base64.encodeToString(histBlob, Base64.NO_WRAP))
            dav.put(histUrl, JSONObject().put("v", 1).put("points", points).toString().toByteArray(Charsets.UTF_8), creds)
        }
        LogFile.log(TAG, "current position published in pos/ (shared folder)")
    }

    /** Reads config.bin (MLS-encrypted): group name, retention and members. */
    @Throws(Exception::class)
    fun readConfig(): GroupConfig {
        val blob = dav.get("${session.webdavBase}/config.bin", creds)
        return GroupConfig.fromJson(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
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

        for (e in dav.list("$root/pos", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val known = if (all) null else etags[e.href]
            if (known != null && known == e.etag) continue // unchanged since the last sync
            val fileMember = e.href.substringAfterLast('/').removeSuffix(".bin")
            try {
                val blob = dav.get(e.href, creds)
                val plain = engine.decryptApplicationMessage(blob)
                points.put(JSONObject(String(plain, Charsets.UTF_8)))
                etags[e.href] = e.etag ?: ""
            } catch (ex: Exception) {
                if (all && fileMember == session.memberId) {
                    // Our own position, unreadable after a restore: local cache.
                    SecureStore.loadOwnLastPosition(context)?.let {
                        points.put(JSONObject(it))
                        LogFile.log(TAG, "own position served from the local cache")
                    }
                } else {
                    LogFile.log(TAG, "position ignored (${e.href.substringAfterLast('/')}): ${ex.message}")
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
                LogFile.log(TAG, "non-applicable MLS message ignored: ${ex.message}")
            }
        }

        SecureStore.saveSyncEtags(context, etags)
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
