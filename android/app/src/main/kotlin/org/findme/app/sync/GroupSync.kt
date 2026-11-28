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
 * Synchro du groupe (MVP, sans push — ADR 14 adapté) :
 * - envoi : position courante chiffrée MLS dans pos/<memberId>.bin (réécrit à chaque envoi) et
 *   appended dans hist/YYYY-MM-DD/<memberId>.bin (tableau JSON de blobs MLS base64, réécrit) ;
 * - réception : polling PROPFIND Depth:1 + ETags (seuls les fichiers nouveaux/modifiés sont
 *   téléchargés et déchiffrés), traitement des messages MLS relayés dans mls/ ;
 * - purge coopérative des hist/ trop vieux selon la rétention du groupe (ADR 9).
 *
 * Un seul fichier par membre réécrit : aucun conflit d'écriture, pas de croissance infinie
 * pour la position courante.
 */
class GroupSync(
    private val dav: WebDavClient,
    private val engine: MlsEngine,
    private val session: GroupSession,
    private val creds: DavCredentials,
) {

    companion object {
        private const val TAG = "GroupSync"

        /** Construit le client de synchro pour une session : compte Murena (admin) ou lien public (membre). */
        fun forSession(
            dav: WebDavClient,
            engine: MlsEngine,
            session: GroupSession,
            account: MurenaClient.AppCredentials?,
        ): GroupSync {
            val creds = when (session.davMode) {
                DavMode.ACCOUNT -> {
                    val a = account ?: throw IllegalStateException("Session admin sans compte Murena")
                    DavCredentials.Account(a.loginName, a.appPassword)
                }
                DavMode.PUBLIC_LINK -> DavCredentials.PublicLink(
                    session.publicToken ?: throw IllegalStateException("Session lien public sans token"),
                    session.publicPassword,
                )
            }
            return GroupSync(dav, engine, session, creds)
        }
    }

    /**
     * Chiffre (MLS) et publie la position courante du membre dans le dossier partagé du groupe.
     * ADR 15 révisé : le dossier partagé ne reçoit QUE la dernière position (pos/<memberId>.bin,
     * réécrit à chaque envoi) — l'historique complet reste dans le dossier privé du compte
     * (voir [SoloSync]) ; [includeHistory] ne sert plus qu'à réparer d'anciens groupes.
     */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String, includeHistory: Boolean = false) {
        val root = session.webdavBase
        // Cache local de notre propre position/trace en clair : après une restauration d'état MLS,
        // on ne peut plus déchiffrer nos propres blobs (sentKeys transient côté lib).
        SecureStore.saveOwnLastPosition(context, geojson)
        SecureStore.saveOwnTracePoint(context, geojson, SecureStore.loadUserRetentionDays(context))
        val blob = engine.encryptApplicationMessage(geojson.toByteArray(Charsets.UTF_8))

        // Position courante : un fichier par membre, réécrit à chaque envoi.
        dav.put("$root/pos/${session.memberId}.bin", blob, creds)

        if (includeHistory) {
            // Historique du jour : tableau de blobs MLS (base64), réécrit. L'enveloppe JSON ne
            // contient que des ciphertexts — aucun contenu en clair côté serveur.
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())
            val histUrl = "$root/hist/$day/${session.memberId}.bin"
            dav.mkcol("$root/hist/$day", creds) // 405 = existe déjà ; PUT exige le parent (sinon 409)
            val points = try {
                val existing = dav.get(histUrl, creds)
                JSONObject(String(existing, Charsets.UTF_8)).optJSONArray("points") ?: JSONArray()
            } catch (e: Exception) {
                JSONArray() // 404 = première position du jour
            }
            points.put(Base64.encodeToString(blob, Base64.NO_WRAP))
            dav.put(histUrl, JSONObject().put("v", 1).put("points", points).toString().toByteArray(Charsets.UTF_8), creds)
        }
        LogFile.log(TAG, "position courante publiée dans pos/ (dossier partagé)")
    }

    /** Lit config.bin (chiffrée MLS) : nom, rétention et membres du groupe. */
    @Throws(Exception::class)
    fun readConfig(): GroupConfig {
        val blob = dav.get("${session.webdavBase}/config.bin", creds)
        return GroupConfig.fromJson(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
    }

    /**
     * Télécharge et déchiffre (MLS) les positions des membres, applique les messages MLS relayés
     * (mls/), renvoie les positions sous forme de JSONArray GeoJSON (Feature/Point).
     *
     * @param all si true, ignore le cache d'ETags et relit tous les fichiers pos/ (pour la carte) ;
     *   sinon ne télécharge que les fichiers modifiés depuis le dernier sync (polling périodique).
     *   Notre propre fichier pos/ peut devenir illisible après restauration d'état MLS (clés
     *   own-sent transient côté lib) : dans ce cas, repli sur la dernière position mise en cache
     *   localement quand [all] est true.
     */
    @Throws(Exception::class)
    fun syncPositions(context: Context, all: Boolean = false): JSONArray {
        val root = session.webdavBase
        val etags = SecureStore.loadSyncEtags(context)
        val points = JSONArray()

        for (e in dav.list("$root/pos", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val known = if (all) null else etags[e.href]
            if (known != null && known == e.etag) continue // inchangé depuis le dernier sync
            val fileMember = e.href.substringAfterLast('/').removeSuffix(".bin")
            try {
                val blob = dav.get(e.href, creds)
                val plain = engine.decryptApplicationMessage(blob)
                points.put(JSONObject(String(plain, Charsets.UTF_8)))
                etags[e.href] = e.etag ?: ""
            } catch (ex: Exception) {
                if (all && fileMember == session.memberId) {
                    // Notre propre position, illisible après restauration : cache local.
                    SecureStore.loadOwnLastPosition(context)?.let {
                        points.put(JSONObject(it))
                        LogFile.log(TAG, "propre position servie depuis le cache local")
                    }
                } else {
                    LogFile.log(TAG, "position ignorée (${e.href.substringAfterLast('/')}): ${ex.message}")
                }
            }
        }

        // Messages MLS relayés (Commit/Proposal/Welcome des autres membres).
        for (e in dav.list("$root/mls", creds)) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val key = "mls:" + e.href
            if (etags[key] != null && etags[key] == e.etag) continue
            try {
                engine.processRelayedMessage(dav.get(e.href, creds))
                etags[key] = e.etag ?: ""
            } catch (ex: Exception) {
                LogFile.log(TAG, "message MLS non applicable ignoré: ${ex.message}")
            }
        }

        SecureStore.saveSyncEtags(context, etags)
        return points
    }

    /**
     * Purge coopérative de l'historique (ADR 9, pas de purge serveur en MVP) : supprime les
     * dossiers hist/YYYY-MM-DD/ dont la journée est entièrement plus vieille que la rétention
     * du groupe (retentionDays = 0 → illimité, rien à purger).
     */
    @Throws(Exception::class)
    fun purgeRetention() {
        if (session.retentionDays <= 0) return
        val root = session.webdavBase
        val cutoff = System.currentTimeMillis() - session.retentionDays * 24L * 60 * 60 * 1000
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        for (e in dav.list("$root/hist", creds)) {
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
                LogFile.log(TAG, "hist/$day purgé (rétention ${session.retentionDays} j)")
            }
        }
    }
}
