package org.findme.app.webdav

import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.findme.app.auth.MurenaClient.AuthException
import org.findme.app.util.LogFile
import org.json.JSONObject
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * Identifiants WebDAV (Basic Auth) — deux profils (docs/ARCHITECTURE.md §3) :
 * - [Account] : compte Murena (créateur/admin), login + mot de passe d'application (Login Flow v2),
 *   endpoints /remote.php/webdav/ ou /remote.php/dav/files/{login}/ ;
 * - [PublicLink] : membre sans compte, le token du lien public sert d'identifiant sur
 *   /public.php/webdav/ (mot de passe du lien si défini).
 */
sealed interface DavCredentials {
    val authHeader: String

    data class Account(val login: String, val appPassword: String) : DavCredentials {
        override val authHeader: String
            get() = Credentials.basic(login, appPassword, StandardCharsets.UTF_8)
    }

    data class PublicLink(val token: String, val password: String?) : DavCredentials {
        override val authHeader: String
            get() = Credentials.basic(token, password ?: "", StandardCharsets.UTF_8)
    }
}

/**
 * Client WebDAV (Nextcloud/Murena) sur OkHttp — HttpURLConnection d'Android refuse les méthodes
 * arbitraires (PROPFIND/MKCOL/DELETE), OkHttp les accepte. TLS = autorités système par défaut,
 * aucune CA custom (voir res/xml/network_security_config.xml).
 *
 * L'en-tête Basic n'est construit que dans [DavCredentials.authHeader], jamais journalisé
 * ni concaténé dans une URL.
 *
 * Repris de ShareMyLoc (MurenaClient), éclaté en client WebDAV générique + création de partage OCS.
 */
class WebDavClient(private val http: OkHttpClient = defaultHttp()) {

    companion object {
        private const val TAG = "WebDavClient"
        private const val TIMEOUT_MS = 20000L
        private const val USER_AGENT = "FindMe/0.1 (Android; WebDAV)"

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Entrée d'un PROPFIND Depth:1 (fichier ou dossier). */
    data class DavEntry(
        val href: String,          // URL absolue
        val etag: String?,         // pour ne re-télécharger que les fichiers modifiés
        val size: Long,
        val lastModified: String?,
        val isCollection: Boolean, // true = dossier (href se termine par '/')
    )

    /** Partage public créé via l'API OCS. */
    data class OcsShare(val token: String, val id: Long)

    /** PROPFIND — test de connexion authentifié. Renvoie le code HTTP. */
    @Throws(IOException::class)
    fun propfind(url: String, creds: DavCredentials, depth: Int = 0): Int {
        val req = Request.Builder()
            .url(url)
            .method("PROPFIND", null)
            .header("Depth", depth.toString())
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            resp.body?.string() // consomme la réponse
            LogFile.log(TAG, "PROPFIND $url -> ${resp.code}")
            return resp.code
        }
    }

    /**
     * PROPFIND Depth:1 — liste le contenu d'un dossier (href absolus + ETag + taille + date).
     * Les dossiers sont inclus avec isCollection=true (ex. les hist/YYYY-MM-DD/ pour la purge).
     */
    @Throws(IOException::class)
    fun list(folderUrl: String, creds: DavCredentials): List<DavEntry> {
        val req = Request.Builder()
            .url(folderUrl)
            .method("PROPFIND", null)
            .header("Depth", "1")
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            val code = resp.code
            LogFile.log(TAG, "PROPFIND(Depth:1) $folderUrl -> $code")
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code : identifiants WebDAV refusés (mot de passe d'application révoqué, ou lien public invalide ?).")
            }
            if (code != 207 && code != 200) {
                throw IOException("PROPFIND HTTP $code")
            }
            val origin = folderUrl.substring(0, folderUrl.indexOf("/", folderUrl.indexOf("://") + 3))
            val responseP = Pattern.compile("(?is)<(?:[a-z0-9]+:)?response>(.*?)</(?:[a-z0-9]+:)?response>")
            val hrefP = Pattern.compile("(?is)<(?:[a-z0-9]+:)?href>([^<]+)</(?:[a-z0-9]+:)?href>")
            val etagP = Pattern.compile("(?is)<(?:[a-z0-9]+:)?getetag>([^<]+)</(?:[a-z0-9]+:)?getetag>")
            val sizeP = Pattern.compile("(?is)<(?:[a-z0-9]+:)?getcontentlength>([^<]+)</(?:[a-z0-9]+:)?getcontentlength>")
            val dateP = Pattern.compile("(?is)<(?:[a-z0-9]+:)?getlastmodified>([^<]+)</(?:[a-z0-9]+:)?getlastmodified>")
            val collectionP = Pattern.compile("(?i)<(?:[a-z0-9]+:)?collection\\s*/?>")
            fun extract(block: String, p: Pattern): String? {
                val mm = p.matcher(block)
                return if (mm.find()) mm.group(1).trim() else null
            }
            val entries = mutableListOf<DavEntry>()
            val m = responseP.matcher(body)
            while (m.find()) {
                val block = m.group(1)
                val href = extract(block, hrefP) ?: continue
                entries.add(
                    DavEntry(
                        href = origin + URLDecoder.decode(href, "UTF-8"),
                        etag = extract(block, etagP)?.trim('"'),
                        size = extract(block, sizeP)?.toLongOrNull() ?: -1L,
                        lastModified = extract(block, dateP),
                        isCollection = collectionP.matcher(block).find(),
                    )
                )
            }
            return entries
        }
    }

    /** MKCOL — crée un dossier. 405 = il existe déjà, ce qui est acceptable. */
    @Throws(IOException::class)
    fun mkcol(folderUrl: String, creds: DavCredentials) {
        val req = Request.Builder()
            .url(folderUrl)
            .method("MKCOL", null)
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            resp.body?.string()
            val code = resp.code
            LogFile.log(TAG, "MKCOL $folderUrl -> $code")
            if (code == 201 || code == 200 || code == 405) return
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code : identifiants WebDAV refusés.")
            }
            throw IOException("MKCOL HTTP $code")
        }
    }

    /** PUT — envoie un fichier binaire (contenu chiffré MLS côté app). */
    @Throws(IOException::class)
    fun put(fileUrl: String, content: ByteArray, creds: DavCredentials) {
        val req = Request.Builder()
            .url(fileUrl)
            .put(content.toRequestBody("application/octet-stream".toMediaType()))
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            resp.body?.string()
            val code = resp.code
            LogFile.log(TAG, "PUT $fileUrl -> $code")
            if (code in 200..299) return
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code : identifiants WebDAV refusés.")
            }
            throw IOException("PUT HTTP $code")
        }
    }

    /** GET — télécharge un fichier. Renvoie son contenu binaire. */
    @Throws(IOException::class)
    fun get(fileUrl: String, creds: DavCredentials): ByteArray {
        val req = Request.Builder()
            .url(fileUrl)
            .get()
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val data = resp.body?.bytes() ?: ByteArray(0)
            val code = resp.code
            LogFile.log(TAG, "GET $fileUrl -> $code (${data.size} octets)")
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code : identifiants WebDAV refusés.")
            }
            if (code != 200) {
                throw IOException("GET HTTP $code")
            }
            return data
        }
    }

    /** DELETE — supprime un fichier/dossier. 404 = déjà absent, acceptable. */
    @Throws(IOException::class)
    fun delete(url: String, creds: DavCredentials) {
        val req = Request.Builder()
            .url(url)
            .delete()
            .header("Authorization", creds.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            resp.body?.string()
            val code = resp.code
            LogFile.log(TAG, "DELETE $url -> $code")
            if (code == 200 || code == 204 || code == 404) return
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code : identifiants WebDAV refusés.")
            }
            throw IOException("DELETE HTTP $code")
        }
    }

    /** Essaie les endpoints WebDAV usuels du compte Murena et renvoie le premier qui répond 200/207. */
    @Throws(IOException::class)
    fun findAccountBase(serverUrl: String, account: DavCredentials.Account): String {
        val paths = listOf(
            "/remote.php/webdav/",
            "/remote.php/dav/files/${account.login}/",
        )
        var last: IOException? = null
        for (p in paths) {
            val base = serverUrl + p
            try {
                val code = propfind(base, account, 0)
                if (code == 200 || code == 207) {
                    return base
                }
                if (code == 401 || code == 403) {
                    throw AuthException(
                        "HTTP $code : mot de passe d'application refusé (invalide ou révoqué ?). " +
                            "Reconnectez-vous pour en générer un nouveau."
                    )
                }
            } catch (e: AuthException) {
                throw e
            } catch (e: IOException) {
                last = e
                LogFile.log(TAG, "PROPFIND $base -> erreur ${e.message}")
            }
        }
        throw IOException(
            "Aucun endpoint WebDAV accessible sur $serverUrl" +
                (last?.let { " (${it.message})" } ?: "")
        )
    }

    /** Base WebDAV d'un lien public : /public.php/webdav/ (le token du partage est l'identifiant). */
    fun publicBase(serverUrl: String): String = "$serverUrl/public.php/webdav/"

    /**
     * Crée un partage public éditable via l'API OCS (shareType=3, permissions=15 =
     * lecture 1 + mise à jour 2 + création 4 + suppression 8), mot de passe de lien optionnel.
     * Renvoie le token public, utilisé dans le lien findme://join#... et en Basic Auth
     * sur /public.php/webdav/.
     */
    @Throws(IOException::class)
    fun createPublicShare(
        serverUrl: String,
        account: DavCredentials.Account,
        path: String,
        permissions: Int = 15,
        password: String? = null,
    ): OcsShare {
        val url = "$serverUrl/ocs/v2.php/apps/files_sharing/api/v1/shares"
        val form = FormBody.Builder()
            .add("path", path)
            .add("shareType", "3")
            .add("permissions", permissions.toString())
        if (!password.isNullOrEmpty()) {
            form.add("password", password)
        }
        val req = Request.Builder()
            .url(url)
            .post(form.build())
            .header("OCS-APIRequest", "true")
            .header("Accept", "application/json")
            .header("Authorization", account.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            LogFile.log(TAG, "OCS POST shares path=$path -> ${resp.code}")
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code} : mot de passe d'application refusé.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS share HTTP ${resp.code} : ${body.take(200)}")
            }
            try {
                val data = JSONObject(body).getJSONObject("ocs").getJSONObject("data")
                return OcsShare(token = data.getString("token"), id = data.optLong("id"))
            } catch (e: Exception) {
                throw IOException("Réponse OCS illisible")
            }
        }
    }
}
