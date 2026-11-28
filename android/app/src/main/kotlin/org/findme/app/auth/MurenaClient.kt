package org.findme.app.auth

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.findme.app.util.LogFile
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Client Murena / Nextcloud — authentification par Login Flow v2 uniquement
 * (https://docs.nextcloud.com/server/latest/developer_manual/client_apis/LoginFlow/).
 *
 * L'application ne demande JAMAIS le mot de passe du compte Murena : l'utilisateur se connecte
 * via la WebView isolée de [LoginFlowActivity] (SSO Murena inclus), et l'app reçoit un
 * « mot de passe d'application » dédié, révocable à tout moment depuis les réglages du compte.
 * C'est ce mot de passe qui sert ensuite en Basic Auth sur WebDAV (voir webdav/WebDavClient).
 *
 * Sécurité transport : HTTPS obligatoire ([normalizeServerUrl]), TLS laissée au système
 * (OkHttp utilise les autorités système par défaut ; aucun TrustManager personnalisé),
 * aucune information d'identification dans les logs ni les URL.
 *
 * Repris de ShareMyLoc (MurenaClient), porté en Kotlin.
 */
object MurenaClient {

    private const val TAG = "MurenaClient"
    private const val TIMEOUT_MS = 15000L
    private const val USER_AGENT = "FindMe/0.1 (Android; LoginFlowV2)"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    private val HTTP: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    /** Résultat de l'initialisation du Login Flow v2. */
    data class LoginInit(
        val pollToken: String,
        val pollEndpoint: String,
        val loginUrl: String,
    )

    /** Identifiants d'application reçus en fin de Login Flow v2. */
    data class AppCredentials(
        val server: String,
        val loginName: String,
        val appPassword: String,
    )

    /** Le serveur renvoie 404 tant que l'utilisateur n'a pas validé. */
    class LoginPendingException : Exception("En attente de validation")

    /** 401/403 : le mot de passe d'application est refusé (invalide ou révoqué). */
    class AuthException(message: String) : IOException(message)

    /**
     * Normalise l'URL du serveur et impose HTTPS : les identifiants ne doivent jamais
     * transiter en clair.
     */
    @Throws(IOException::class)
    fun normalizeServerUrl(input: String?): String {
        var url = input?.trim() ?: ""
        if (url.isEmpty()) {
            throw IOException("URL du serveur vide")
        }
        if (!url.contains("://")) {
            url = "https://$url"
        }
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw IOException("URL invalide : $input")
        }
        if (!"https".equals(u.protocol, ignoreCase = true)) {
            throw IOException("HTTPS obligatoire : les identifiants ne transitent jamais en clair.")
        }
        var s = u.toString()
        while (s.endsWith("/")) {
            s = s.substring(0, s.length - 1)
        }
        return s
    }

    /**
     * Page de création de compte de l'instance (Murena Workspace expose /signup/ à la racine
     * du serveur). Ouverte dans la WebView isolée de [LoginFlowActivity] : aucun mot de passe
     * ne transite par l'app.
     */
    fun signupUrl(serverUrl: String): String = "${normalizeServerUrl(serverUrl)}/signup/"

    /**
     * Étape 1 du Login Flow v2 : POST {server}/index.php/login/v2
     * Renvoie l'URL à ouvrir dans la WebView et le couple (token, endpoint) pour le polling.
     */
    @Throws(IOException::class)
    fun startLoginFlow(serverUrl: String): LoginInit {
        val req = Request.Builder()
            .url("$serverUrl/index.php/login/v2")
            .post(ByteArray(0).toRequestBody(null))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()
        HTTP.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            LogFile.log(TAG, "POST /index.php/login/v2 -> ${resp.code}")
            if (resp.code != 200) {
                throw IOException("Init Login Flow HTTP ${resp.code}")
            }
            try {
                val json = JSONObject(body)
                val poll = json.getJSONObject("poll")
                return LoginInit(
                    pollToken = poll.getString("token"),
                    pollEndpoint = poll.getString("endpoint"),
                    loginUrl = json.getString("login"),
                )
            } catch (e: Exception) {
                throw IOException("Réponse Login Flow illisible")
            }
        }
    }

    /**
     * Étape 2 : polling de l'endpoint tant que l'utilisateur n'a pas validé.
     * Lève [LoginPendingException] sur 404, renvoie les identifiants sur 200.
     */
    @Throws(IOException::class, LoginPendingException::class)
    fun pollLoginFlow(pollEndpoint: String, token: String): AppCredentials {
        val json = "{\"token\":" + JSONObject.quote(token) + "}"
        val req = Request.Builder()
            .url(pollEndpoint)
            .post(json.toRequestBody(JSON))
            .header("Accept", "application/json")
            .header("User-Agent", USER_AGENT)
            .build()
        HTTP.newCall(req).execute().use { resp ->
            if (resp.code == 404) {
                throw LoginPendingException()
            }
            val body = resp.body?.string() ?: ""
            if (resp.code != 200) {
                // On joint un extrait du corps (page d'erreur) pour le diagnostic ; aucun secret n'y figure.
                val extrait = if (body.length > 200) body.substring(0, 200) else body
                throw IOException("Poll HTTP ${resp.code} : $extrait")
            }
            try {
                val o = JSONObject(body)
                return AppCredentials(
                    server = o.getString("server"),
                    loginName = o.getString("loginName"),
                    appPassword = o.getString("appPassword"),
                )
            } catch (e: Exception) {
                throw IOException("Réponse poll illisible")
            }
        }
    }
}
