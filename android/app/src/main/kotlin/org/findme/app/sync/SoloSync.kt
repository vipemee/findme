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
 * Mode solo (ADR 15) : l'utilisateur titulaire d'un compte Murena enregistre sa propre trace
 * dans son propre espace WebDAV, sans groupe ni lien public :
 *
 * ```
 * FindMe/solo/
 * ├── config.bin                config chiffrée (message applicatif MLS du groupe solo)
 * ├── pos.bin                   position courante (message MLS chiffré, réécrit à chaque envoi)
 * └── hist/YYYY-MM-DD.bin       historique du jour (tableau JSON de blobs MLS base64, réécrit)
 * ```
 *
 * Zéro connaissance conservé : le chiffrement est celui d'un groupe MLS à un seul membre
 * (créé localement via [MlsKmpEngine.createGroup], état persisté séparément dans
 * [SecureStore.saveSoloMlsState] via [MlsEngines.soloEngine]). Le serveur Murena ne peut
 * rien lire.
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

        fun soloBase(webdavBase: String): String =
            webdavBase.trimEnd('/') + "/${GroupRepository.ROOT_FOLDER}/$SOLO_FOLDER"

        private fun dayStamp(): String =
            SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .format(Date())

        /**
         * Prépare le mode solo pour un compte Murena : restaure l'état MLS solo persisté, ou
         * crée le groupe solo (epoch 0) + l'arborescence WebDAV + config.bin chiffrée.
         * Renvoie un [SoloSync] prêt à publier/lire. Le moteur solo est aussi exposé via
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
            val root = soloBase(webdavBase)

            val engine: MlsEngine = MlsEngines.soloEngine ?: run {
                var fresh = MlsKmpEngine()
                SecureStore.loadSoloMlsState(context)?.let { state ->
                    try {
                        fresh.importState(state)
                        LogFile.log(TAG, "état MLS solo restauré (groupe ${fresh.groupId?.take(8)}…)")
                    } catch (e: Exception) {
                        LogFile.log(TAG, "état MLS solo illisible, recréation: ${e.message}")
                        fresh = MlsKmpEngine()
                    }
                }
                MlsEngines.soloEngine = fresh
                fresh
            }

            // Groupe solo déjà créé ? config.bin existe et est déchiffrable → rien à faire.
            val existing = try {
                val blob = dav.get("$root/config.bin", creds)
                GroupConfig.fromJson(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
            } catch (e: Exception) {
                null
            }
            if (existing == null) {
                // Création du groupe MLS solo (local d'abord) + arborescence + config chiffrée.
                val groupId = GroupRepository.newId()
                val created = engine.createGroup(groupId, memberId)
                dav.mkcol(GroupRepository.rootBase(webdavBase), creds) // 405 = existe déjà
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
                LogFile.log(TAG, "groupe solo créé côté WebDAV (FindMe/$SOLO_FOLDER/)")
            }
            return SoloSync(dav, engine, creds, root)
        }
    }

    /** Chiffre (MLS) et publie la position courante + l'historique du jour. */
    @Throws(Exception::class)
    fun publishPosition(context: Context, geojson: String) {

        // Cache local de notre propre trace en clair : après une restauration d'état MLS,
        // on ne peut plus déchiffrer nos propres blobs (sentKeys transient côté lib).
        SecureStore.saveOwnLastPosition(context, geojson)
        SecureStore.saveOwnTracePoint(context, geojson, SecureStore.loadUserRetentionDays(context))
        val blob = engine.encryptApplicationMessage(geojson.toByteArray(Charsets.UTF_8))

        dav.put("$root/pos.bin", blob, creds)

        // hist/ contient directement un fichier <jour>.bin (pas de sous-dossier jour en solo).
        val histUrl = "$root/hist/${dayStamp()}.bin"
        val points = try {
            val existing = dav.get(histUrl, creds)
            JSONObject(String(existing, Charsets.UTF_8)).optJSONArray("points") ?: JSONArray()
        } catch (e: Exception) {
            JSONArray() // 404 = première position du jour
        }
        points.put(Base64.encodeToString(blob, Base64.NO_WRAP))
        dav.put(histUrl, JSONObject().put("v", 1).put("points", points).toString().toByteArray(Charsets.UTF_8), creds)

        // Re-scelle la trace pour la webapp PC si la phrase est mémorisée sur cet appareil
        // (sinon keystore.sealed n'est mis à jour que via Paramètres → export manuel).
        runCatching {
            val pass = SecureStore.loadSealedKeyPassphrase(context)
            if (!pass.isNullOrEmpty()) publishSealedTrace(context, pass)
        }.onFailure { LogFile.log(TAG, "re-scellage trace: ${it.message}") }

        LogFile.log(TAG, "position solo publiée (pos.bin + hist/${dayStamp()}.bin)")
    }

    /** Position courante (pos.bin déchiffrée) ; repli sur le cache local si illisible. */
    fun readCurrentPosition(context: Context): JSONObject? {
        return try {
            val blob = dav.get("$root/pos.bin", creds)
            JSONObject(String(engine.decryptApplicationMessage(blob), Charsets.UTF_8))
        } catch (e: Exception) {
            SecureStore.loadOwnLastPosition(context)?.let { JSONObject(it) }
        }
    }

    /**
     * Trace complète : points de hist/ (jours ≤ maxDays, 0 = illimité) déchiffrés côté serveur
     * + pos.bin + **cache local en clair** (nos propres blobs deviennent illisibles après une
     * restauration d'état MLS — sentKeys transient — donc la trace locale est la source fiable
     * pour les points publiés par cet appareil). Fusion par timestamp, triée, en JSONArray GeoJSON.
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

        // 1. Cache local en clair (toujours lisible).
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

        // 2. Points serveur déchiffrables (publiés avant la restauration d'état, ou autre appareil).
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
                        // Point publié par nous après une restauration d'état : déjà dans le
                        // cache local, on l'ignore ici.
                        LogFile.log(TAG, "point hist/$day non déchiffrable (cache local utilisé): ${ex.message}")
                    }
                }
            } catch (ex: Exception) {
                LogFile.log(TAG, "hist/$day illisible: ${ex.message}")
            }
        }
        readCurrentPosition(context)?.let { add(it) }

        return JSONArray(byTs.values.toList())
    }

    /**
     * Publie la trace personnelle scellée (`keystore.sealed`) : la trace en clair (GeoJSON,
     * cache local — source fiable car nos propres blobs MLS redeviennent illisibles après
     * restauration d'état) chiffrée avec la phrase de passe de l'utilisateur
     * (voir [org.findme.app.mls.SealedKey]). La webapp locale (PC) la déchiffre dans le
     * navigateur avec la même phrase — modèle Nextcloud E2E : le serveur ne voit que du
     * chiffré. Enveloppe JSON : { v, kind: "findme-trace", exportedAt, features: [...] }.
     */
    @Throws(Exception::class)
    fun publishSealedTrace(context: Context, passphrase: String) {
        val byTs = sortedMapOf<String, JSONObject>()
        val trace = SecureStore.loadOwnTrace(context)
        for (i in 0 until trace.length()) {
            val f = trace.optJSONObject(i) ?: continue
            val ts = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""
            if (ts.isNotEmpty()) byTs[ts] = f
        }
        SecureStore.loadOwnLastPosition(context)?.let {
            runCatching { JSONObject(it) }.getOrNull()?.let { f ->
                val ts = f.optJSONObject("properties")?.optString("timestamp", "") ?: ""
                if (ts.isNotEmpty()) byTs[ts] = f
            }
        }
        val envelope = JSONObject()
            .put("v", 1)
            .put("kind", "findme-trace")
            .put("exportedAt", GroupRepository.isoNow())
            .put("features", JSONArray(byTs.values.toList()))
        val sealed = org.findme.app.mls.SealedKey.seal(envelope.toString().toByteArray(Charsets.UTF_8), passphrase)
        dav.put("$root/keystore.sealed", sealed, creds)
        LogFile.log(TAG, "keystore.sealed publié (${sealed.size} octets, ${byTs.size} points)")
    }

    /** Purge coopérative de l'historique solo (ADR 9) : supprime les hist/ trop vieux. */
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
                LogFile.log(TAG, "hist/$day purgé (rétention ${retentionDays} j)")
            }
        }
    }
}
