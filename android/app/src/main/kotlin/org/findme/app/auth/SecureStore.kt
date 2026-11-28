package org.findme.app.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import org.findme.app.mls.DavMode
import org.findme.app.mls.GroupRole
import org.findme.app.mls.GroupSession
import java.security.SecureRandom

/**
 * Stockage au repos des secrets FindMe : mot de passe d'application Murena, session de groupe
 * active et état MLS sérialisé.
 *
 * EncryptedSharedPreferences : la clé maître AES-256-GCM est stockée dans l'Android Keystore
 * (backed par le matériel quand l'appareil le permet), et les préférences sont chiffrées
 * (AES256-SIV pour les clés, AES256-GCM pour les valeurs). Aucun secret n'est donc jamais
 * écrit en clair dans /data/data. Repris de ShareMyLoc (SecureStore).
 */
object SecureStore {

    private const val TAG = "SecureStore"
    private const val PREFS_FILE = "findme_secure_prefs"

    // Compte Murena (Login Flow v2)
    private const val KEY_SERVER = "server"
    private const val KEY_LOGIN = "login_name"
    private const val KEY_APP_PASSWORD = "app_password"

    // Session de groupe active
    private const val KEY_GROUP_SERVER = "group_server"
    private const val KEY_GROUP_ID = "group_id"
    private const val KEY_GROUP_NAME = "group_name"
    private const val KEY_MEMBER_ID = "member_id"
    private const val KEY_ROLE = "role"
    private const val KEY_DAV_MODE = "dav_mode"
    private const val KEY_WEBDAV_BASE = "webdav_base"
    private const val KEY_PUBLIC_TOKEN = "public_token"
    private const val KEY_PUBLIC_PASSWORD = "public_password"
    private const val KEY_RETENTION_DAYS = "retention_days"
    private const val KEY_INVITE_LINK = "invite_link"

    // État MLS sérialisé (base64), lui-même stocké chiffré par EncryptedSharedPreferences
    private const val KEY_MLS_STATE = "mls_state_b64"

    // État MLS du mode solo (groupe MLS à un seul membre, dossier FindMe/solo/ du compte) :
    // stocké séparément de l'état du groupe partagé pour pouvoir les restaurer tous les deux.
    private const val KEY_SOLO_MLS_STATE = "solo_mls_state_b64"

    // ETags des derniers fichiers synchronisés (JSON href -> etag), pour ne re-télécharger
    // que les fichiers nouveaux/modifiés lors du polling PROPFIND
    private const val KEY_SYNC_ETAGS = "sync_etags_json"

    // Le partage en direct était-il actif à la fermeture de l'app (redémarrage à la réouverture)
    private const val KEY_SHARING_ACTIVE = "sharing_active"

    // Dernière position publiée (GeoJSON en clair) : mls-kmp ne permet pas de déchiffrer ses
    // propres messages après une restauration d'état (sentKeys transient) -> cache local.
    private const val KEY_OWN_LAST_POSITION = "own_last_position_json"

    // Phrase de passe de la clé scellée (keystore.sealed), mémorisée UNIQUEMENT si
    // l'utilisateur a coché « mémoriser sur cet appareil » : stockée chiffrée at rest
    // (EncryptedSharedPreferences, master key Android Keystore). Sert aux re-scellés
    // automatiques de la trace à chaque publication de position (webapp PC à jour).
    private const val KEY_SEALED_PASSPHRASE = "sealed_key_passphrase"

    // Trace locale en clair (tableau GeoJSON de nos propres points) : même limitation MLS
    // (nos propres blobs hist/ deviennent illisibles après restauration d'état), la trace solo
    // est donc aussi maintenue en local, purgée selon la rétention choisie (ADR 9/15).
    private const val KEY_OWN_TRACE = "own_trace_json"

    // File d'attente hors-ligne des positions publiées (GeoJSON en clair) : si le serveur
    // WebDAV est indisponible (réseau coupé…), les positions sont stockées localement et
    // réexpédiées dans l'ordre dès que le réseau revient (ADR 15).
    private const val KEY_PENDING_POSITIONS = "pending_positions_json"

    // Config du groupe actif en clair (JSON) : config.bin chiffré MLS peut devenir illisible
    // après restauration (même raison) -> copie locale chiffrée par EncryptedSharedPreferences.
    private const val KEY_GROUP_CONFIG = "group_config_json"

    // Profondeur d'historique préférée de l'utilisateur (jours, 0 = illimité) : réglage
    // utilisateur dans les paramètres, utilisé comme défaut à la création d'un groupe et
    // appliqué à la session de groupe active (purge de hist/).
    private const val KEY_USER_RETENTION_DAYS = "user_retention_days"

    @Throws(Exception::class)
    private fun prefs(context: Context): SharedPreferences {
        val masterKey = MasterKey.Builder(context.applicationContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            context.applicationContext,
            PREFS_FILE,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun saveAccount(context: Context, creds: MurenaClient.AppCredentials) {
        try {
            prefs(context).edit()
                .putString(KEY_SERVER, creds.server)
                .putString(KEY_LOGIN, creds.loginName)
                .putString(KEY_APP_PASSWORD, creds.appPassword)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage chiffré des identifiants", e)
        }
    }

    fun loadAccount(context: Context): MurenaClient.AppCredentials? {
        try {
            val p = prefs(context)
            val server = p.getString(KEY_SERVER, null)
            val login = p.getString(KEY_LOGIN, null)
            val appPassword = p.getString(KEY_APP_PASSWORD, null)
            if (server != null && login != null && appPassword != null) {
                return MurenaClient.AppCredentials(server, login, appPassword)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture chiffrée des identifiants", e)
        }
        return null
    }

    fun saveGroupSession(context: Context, s: GroupSession) {
        try {
            prefs(context).edit()
                .putString(KEY_GROUP_SERVER, s.server)
                .putString(KEY_GROUP_ID, s.groupId)
                .putString(KEY_GROUP_NAME, s.groupName)
                .putString(KEY_MEMBER_ID, s.memberId)
                .putString(KEY_ROLE, s.role.name)
                .putString(KEY_DAV_MODE, s.davMode.name)
                .putString(KEY_WEBDAV_BASE, s.webdavBase)
                .putString(KEY_PUBLIC_TOKEN, s.publicToken)
                .putString(KEY_PUBLIC_PASSWORD, s.publicPassword)
                .putInt(KEY_RETENTION_DAYS, s.retentionDays)
                .putString(KEY_INVITE_LINK, s.inviteLink)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage chiffré de la session de groupe", e)
        }
    }

    fun loadGroupSession(context: Context): GroupSession? {
        try {
            val p = prefs(context)
            val server = p.getString(KEY_GROUP_SERVER, null)
            val groupId = p.getString(KEY_GROUP_ID, null)
            val memberId = p.getString(KEY_MEMBER_ID, null)
            if (server == null || groupId == null || memberId == null) {
                return null
            }
            return GroupSession(
                server = server,
                groupId = groupId,
                groupName = p.getString(KEY_GROUP_NAME, "") ?: "",
                memberId = memberId,
                role = GroupRole.valueOf(p.getString(KEY_ROLE, GroupRole.MEMBER.name)!!),
                davMode = DavMode.valueOf(p.getString(KEY_DAV_MODE, DavMode.ACCOUNT.name)!!),
                webdavBase = p.getString(KEY_WEBDAV_BASE, "") ?: "",
                publicToken = p.getString(KEY_PUBLIC_TOKEN, null),
                publicPassword = p.getString(KEY_PUBLIC_PASSWORD, null),
                retentionDays = p.getInt(KEY_RETENTION_DAYS, 30),
                inviteLink = p.getString(KEY_INVITE_LINK, "") ?: "",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture chiffrée de la session de groupe", e)
            return null
        }
    }

    /** État MLS sérialisé par MlsEngine.exportState(), encodé base64. */
    fun saveMlsState(context: Context, state: ByteArray) {
        try {
            prefs(context).edit()
                .putString(KEY_MLS_STATE, Base64.encodeToString(state, Base64.NO_WRAP))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage chiffré de l'état MLS", e)
        }
    }

    fun loadMlsState(context: Context): ByteArray? {
        try {
            val b64 = prefs(context).getString(KEY_MLS_STATE, null) ?: return null
            return Base64.decode(b64, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture chiffrée de l'état MLS", e)
            return null
        }
    }

    /** État MLS du mode solo (groupe à un seul membre), encodé base64. */
    fun saveSoloMlsState(context: Context, state: ByteArray) {
        try {
            prefs(context).edit()
                .putString(KEY_SOLO_MLS_STATE, Base64.encodeToString(state, Base64.NO_WRAP))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage chiffré de l'état MLS solo", e)
        }
    }

    fun loadSoloMlsState(context: Context): ByteArray? {
        try {
            val b64 = prefs(context).getString(KEY_SOLO_MLS_STATE, null) ?: return null
            return Base64.decode(b64, Base64.NO_WRAP)
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture chiffrée de l'état MLS solo", e)
            return null
        }
    }

    /**
     * Identifiant de membre aléatoire (hex 128 bits) : nom de fichier `keypackages/<memberId>.bin`,
     * `pos/<memberId>.bin`, etc. Le nom ne révèle rien sur l'identité du membre.
     */
    @Synchronized
    fun getOrCreateMemberId(context: Context): String {
        try {
            val p = prefs(context)
            p.getString(KEY_MEMBER_ID, null)?.let { return it }
            val id = ByteArray(16)
            SecureRandom().nextBytes(id)
            val hex = id.joinToString("") { "%02x".format(it) }
            p.edit().putString(KEY_MEMBER_ID, hex).apply()
            return hex
        } catch (e: Exception) {
            Log.e(TAG, "Échec génération memberId", e)
            throw IllegalStateException("Stockage sécurisé indisponible", e)
        }
    }

    fun saveSyncEtags(context: Context, etags: Map<String, String>) {
        try {
            prefs(context).edit()
                .putString(KEY_SYNC_ETAGS, JSONObject(etags).toString())
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage des ETags de synchro", e)
        }
    }

    fun loadSyncEtags(context: Context): MutableMap<String, String> {
        try {
            val s = prefs(context).getString(KEY_SYNC_ETAGS, null) ?: return mutableMapOf()
            val o = JSONObject(s)
            val m = mutableMapOf<String, String>()
            for (k in o.keys()) {
                m[k] = o.getString(k)
            }
            return m
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture des ETags de synchro", e)
            return mutableMapOf()
        }
    }

    fun saveSharingActive(context: Context, active: Boolean) {
        try {
            prefs(context).edit().putBoolean(KEY_SHARING_ACTIVE, active).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage du flag de partage", e)
        }
    }

    fun loadSharingActive(context: Context): Boolean {
        return try {
            prefs(context).getBoolean(KEY_SHARING_ACTIVE, false)
        } catch (e: Exception) {
            false
        }
    }

    fun saveOwnLastPosition(context: Context, geojson: String) {
        try {
            prefs(context).edit().putString(KEY_OWN_LAST_POSITION, geojson).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec cache position locale", e)
        }
    }

    fun loadOwnLastPosition(context: Context): String? {
        return try {
            prefs(context).getString(KEY_OWN_LAST_POSITION, null)
        } catch (e: Exception) {
            null
        }
    }

    /** Ajoute un point (GeoJSON) à la trace locale en clair, en la purgeant selon la rétention. */
    fun saveOwnTracePoint(context: Context, geojson: String, retentionDays: Int = 0) {
        try {
            val p = prefs(context)
            val arr = try {
                JSONArray(p.getString(KEY_OWN_TRACE, null) ?: "[]")
            } catch (e: Exception) {
                JSONArray()
            }
            arr.put(JSONObject(geojson))
            // Purge locale des points plus vieux que la rétention (0 = illimité).
            if (retentionDays > 0) {
                val cutoff = System.currentTimeMillis() - retentionDays * 24L * 60 * 60 * 1000
                val kept = JSONArray()
                for (i in 0 until arr.length()) {
                    val ts = arr.optJSONObject(i)?.optJSONObject("properties")?.optString("timestamp", "") ?: ""
                    val t = try {
                        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
                            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                            .parse(ts)?.time
                    } catch (e: Exception) {
                        null
                    }
                    if (t == null || t >= cutoff) kept.put(arr.get(i))
                }
                p.edit().putString(KEY_OWN_TRACE, kept.toString()).apply()
            } else {
                p.edit().putString(KEY_OWN_TRACE, arr.toString()).apply()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Échec cache trace locale", e)
        }
    }

    /** Mémorise (ou oublie) la phrase de passe de la clé scellée, chiffrée at rest. */
    fun saveSealedKeyPassphrase(context: Context, passphrase: String?) {
        try {
            val e = prefs(context).edit()
            if (passphrase.isNullOrEmpty()) e.remove(KEY_SEALED_PASSPHRASE) else e.putString(KEY_SEALED_PASSPHRASE, passphrase)
            e.apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec stockage phrase clé scellée", e)
        }
    }

    fun loadSealedKeyPassphrase(context: Context): String? =
        try {
            prefs(context).getString(KEY_SEALED_PASSPHRASE, null)
        } catch (e: Exception) {
            null
        }

    /** Trace locale en clair (JSONArray GeoJSON de nos propres points publiés). */
    fun loadOwnTrace(context: Context): JSONArray {
        return try {
            JSONArray(prefs(context).getString(KEY_OWN_TRACE, null) ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** Ajoute une position à la file d'attente hors-ligne (la plus récente en dernier). */
    fun enqueuePendingPosition(context: Context, geojson: String) {
        try {
            val p = prefs(context)
            val arr = try {
                JSONArray(p.getString(KEY_PENDING_POSITIONS, null) ?: "[]")
            } catch (e: Exception) {
                JSONArray()
            }
            arr.put(JSONObject(geojson))
            p.edit().putString(KEY_PENDING_POSITIONS, arr.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec file d'attente positions", e)
        }
    }

    /** Positions en attente d'envoi (JSONArray GeoJSON, ordre chronologique). */
    fun loadPendingPositions(context: Context): JSONArray {
        return try {
            JSONArray(prefs(context).getString(KEY_PENDING_POSITIONS, null) ?: "[]")
        } catch (e: Exception) {
            JSONArray()
        }
    }

    /** Réécrit la file d'attente (après envoi des premiers éléments). */
    fun savePendingPositions(context: Context, arr: JSONArray) {
        try {
            prefs(context).edit().putString(KEY_PENDING_POSITIONS, arr.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec sauvegarde file d'attente positions", e)
        }
    }

    fun saveGroupConfig(context: Context, configJson: String) {
        try {
            prefs(context).edit().putString(KEY_GROUP_CONFIG, configJson).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec cache config groupe", e)
        }
    }

    fun loadGroupConfig(context: Context): String? {
        return try {
            prefs(context).getString(KEY_GROUP_CONFIG, null)
        } catch (e: Exception) {
            null
        }
    }

    /** Profondeur d'historique préférée de l'utilisateur (jours, 0 = illimité). Défaut : 30 j. */
    fun saveUserRetentionDays(context: Context, days: Int) {
        try {
            prefs(context).edit().putInt(KEY_USER_RETENTION_DAYS, days).apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec stockage rétention utilisateur", e)
        }
    }

    fun loadUserRetentionDays(context: Context): Int {
        return try {
            prefs(context).getInt(KEY_USER_RETENTION_DAYS, 30)
        } catch (e: Exception) {
            30
        }
    }

    // Demande d'adhésion en attente de validation par l'admin : lien d'invitation utilisé +
    // bundle de jointure MLS sérialisé (clés privées du KeyPackage publié, à restaurer dans
    // le moteur avant de pouvoir traiter le Welcome relayé dans mls/).
    private const val KEY_PENDING_INVITE = "pending_invite_link"
    private const val KEY_PENDING_BUNDLE = "pending_bundle_b64"

    /** Demande d'adhésion en attente : lien findme://join#... + bundle MLS de la KeyPackage publiée. */
    data class PendingJoin(val inviteLink: String, val bundle: ByteArray)

    fun savePendingJoin(context: Context, inviteLink: String, bundle: ByteArray) {
        try {
            prefs(context).edit()
                .putString(KEY_PENDING_INVITE, inviteLink)
                .putString(KEY_PENDING_BUNDLE, Base64.encodeToString(bundle, Base64.NO_WRAP))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec du stockage de la jointure en attente", e)
        }
    }

    fun loadPendingJoin(context: Context): PendingJoin? {
        try {
            val p = prefs(context)
            val link = p.getString(KEY_PENDING_INVITE, null) ?: return null
            val bundle = p.getString(KEY_PENDING_BUNDLE, null)?.let { Base64.decode(it, Base64.NO_WRAP) }
                ?: return null
            return PendingJoin(link, bundle)
        } catch (e: Exception) {
            Log.e(TAG, "Échec de la lecture de la jointure en attente", e)
            return null
        }
    }

    fun clearPendingJoin(context: Context) {
        try {
            prefs(context).edit()
                .remove(KEY_PENDING_INVITE)
                .remove(KEY_PENDING_BUNDLE)
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec de l'effacement de la jointure en attente", e)
        }
    }

    /** Efface tous les secrets locaux (déconnexion). */
    fun clearAll(context: Context) {
        try {
            prefs(context).edit().clear().apply()
        } catch (e: Exception) {
            Log.e(TAG, "Échec de l'effacement des secrets", e)
        }
    }
}
