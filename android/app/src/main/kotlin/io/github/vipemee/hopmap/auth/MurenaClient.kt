package io.github.vipemee.hopmap.auth

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import io.github.vipemee.hopmap.util.LogFile
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Murena / Nextcloud client — Login Flow v2 authentication only
 * (https://docs.nextcloud.com/server/latest/developer_manual/client_apis/LoginFlow/).
 *
 * The app NEVER asks for the Murena account password: the user signs in
 * via the isolated WebView of [LoginFlowActivity] (Murena SSO included), and the app receives a
 * dedicated "app password", revocable at any time from the account settings.
 * This password is then used as Basic Auth on WebDAV (see webdav/WebDavClient).
 *
 * Transport security: HTTPS mandatory ([normalizeServerUrl]), TLS left to the system
 * (OkHttp uses the default system authorities; no custom TrustManager),
 * no credentials in logs or URLs.
 *
 * Adapted from ShareMyLoc (MurenaClient), ported to Kotlin.
 */
object MurenaClient {

    private const val TAG = "MurenaClient"
    private const val USER_AGENT = "HopMap/0.1 (Android; LoginFlowV2)"
    private val JSON = "application/json; charset=utf-8".toMediaType()

    /** App context set at startup (HopMapApp) so the HTTP timeout can be a user setting. */
    var appContext: android.content.Context? = null

    private fun timeoutMs(): Long =
        appContext?.let { SecureStore.loadMurenaHttpTimeoutMs(it) } ?: 15_000L

    private val HTTP: OkHttpClient by lazy {
        val t = timeoutMs()
        OkHttpClient.Builder()
            .connectTimeout(t, TimeUnit.MILLISECONDS)
            .readTimeout(t, TimeUnit.MILLISECONDS)
            .writeTimeout(t, TimeUnit.MILLISECONDS)
            .addInterceptor(io.github.vipemee.hopmap.util.UsageInterceptor())
            .build()
    }

    /** Result of the Login Flow v2 initialization. */
    data class LoginInit(
        val pollToken: String,
        val pollEndpoint: String,
        val loginUrl: String,
    )

    /** App credentials received at the end of Login Flow v2. */
    data class AppCredentials(
        val server: String,
        val loginName: String,
        val appPassword: String,
    )

    /** The server returns 404 until the user has approved. */
    class LoginPendingException : Exception("Pending approval")

    /** 401/403: the app password is rejected (invalid or revoked). */
    class AuthException(message: String) : IOException(message)

    /**
     * Normalizes the server URL and enforces HTTPS: credentials must never
     * transit in cleartext.
     */
    @Throws(IOException::class)
    fun normalizeServerUrl(input: String?): String {
        var url = input?.trim() ?: ""
        if (url.isEmpty()) {
            throw IOException("Empty server URL")
        }
        if (!url.contains("://")) {
            url = "https://$url"
        }
        val u = try {
            URL(url)
        } catch (e: Exception) {
            throw IOException("Invalid URL: $input")
        }
        if (!"https".equals(u.protocol, ignoreCase = true)) {
            throw IOException("HTTPS mandatory: credentials never transit in cleartext.")
        }
        var s = u.toString()
        while (s.endsWith("/")) {
            s = s.substring(0, s.length - 1)
        }
        return s
    }

    /**
     * Account creation page of the instance (Murena Workspace exposes /signup/ at the root
     * of the server). Opened in the isolated WebView of [LoginFlowActivity]: no password
     * passes through the app.
     */
    fun signupUrl(serverUrl: String): String = "${normalizeServerUrl(serverUrl)}/signup/"

    /**
     * Login Flow v2 step 1: POST {server}/index.php/login/v2
     * Returns the URL to open in the WebView and the (token, endpoint) pair for polling.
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
                throw IOException("Unreadable Login Flow response")
            }
        }
    }

    /**
     * Step 2: poll the endpoint until the user has approved.
     * Throws [LoginPendingException] on 404, returns the credentials on 200.
     */
    @Throws(IOException::class, LoginPendingException::class)
    /**
     * Revokes the app password server-side (Nextcloud OCS `DELETE /ocs/v2.php/core/apppassword`,
     * authenticated with that same app password). Best effort: returns false when unreachable.
     */
    fun revokeAppPassword(creds: AppCredentials): Boolean = try {
        val req = Request.Builder()
            .url("${normalizeServerUrl(creds.server)}/ocs/v2.php/core/apppassword")
            .delete()
            .header("OCS-APIRequest", "true")
            .header("User-Agent", USER_AGENT)
            .header("Authorization", okhttp3.Credentials.basic(creds.loginName, creds.appPassword))
            .build()
        HTTP.newCall(req).execute().use { it.isSuccessful }
    } catch (e: Exception) {
        false
    }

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
                // Attach an excerpt of the body (error page) for diagnosis; it contains no secret.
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
                throw IOException("Unreadable poll response")
            }
        }
    }
}
