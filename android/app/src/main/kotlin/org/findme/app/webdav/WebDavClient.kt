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
 * WebDAV credentials (Basic Auth) — two profiles (docs/ARCHITECTURE.md §3):
 * - [Account]: Murena account (creator/admin), login + app password (Login Flow v2),
 *   endpoints /remote.php/webdav/ ou /remote.php/dav/files/{login}/ ;
 * - [PublicLink]: member without an account, the public link token serves as identifier on
 *   /public.php/webdav/ (link password if set).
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
 * WebDAV client (Nextcloud/Murena) on OkHttp — Android's HttpURLConnection rejects arbitrary methods
 * (PROPFIND/MKCOL/DELETE), OkHttp accepts them. TLS = default system authorities,
 * no custom CA (see res/xml/network_security_config.xml).
 *
 * The Basic header is only built in [DavCredentials.authHeader], never logged
 * or concatenated into a URL.
 *
 * Adapted from ShareMyLoc (MurenaClient), split into a generic WebDAV client + OCS share creation.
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

    /** Entry of a PROPFIND Depth:1 (file or folder). */
    data class DavEntry(
        val href: String,          // absolute URL
        val etag: String?,         // to re-download only modified files
        val size: Long,
        val lastModified: String?,
        val isCollection: Boolean, // true = folder (href ends with '/')
    )

    /** Public share created via the OCS API. */
    data class OcsShare(val token: String, val id: Long)

    /** PROPFIND — authenticated connectivity test. Returns the HTTP code. */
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
            resp.body?.string() // consumes the response
            LogFile.log(TAG, "PROPFIND $url -> ${resp.code}")
            return resp.code
        }
    }

    /**
     * PROPFIND Depth:1 — lists a folder's content (absolute hrefs + ETag + size + date).
     * Folders are included with isCollection=true (e.g. hist/YYYY-MM-DD/ for the purge).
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
                throw AuthException("HTTP $code: WebDAV credentials rejected (revoked app password, or invalid public link?).")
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

    /** MKCOL — creates a folder. 405 = already exists, which is acceptable. */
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
                throw AuthException("HTTP $code: WebDAV credentials rejected.")
            }
            throw IOException("MKCOL HTTP $code")
        }
    }

    /** PUT — uploads a binary file (MLS-encrypted content on the app side). */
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
                throw AuthException("HTTP $code: WebDAV credentials rejected.")
            }
            throw IOException("PUT HTTP $code")
        }
    }

    /** GET — downloads a file. Returns its binary content. */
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
            LogFile.log(TAG, "GET $fileUrl -> $code (${data.size} bytes)")
            if (code == 401 || code == 403) {
                throw AuthException("HTTP $code: WebDAV credentials rejected.")
            }
            if (code != 200) {
                throw IOException("GET HTTP $code")
            }
            return data
        }
    }

    /** DELETE — deletes a file/folder. 404 = already gone, acceptable. */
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
                throw AuthException("HTTP $code: WebDAV credentials rejected.")
            }
            throw IOException("DELETE HTTP $code")
        }
    }

    /** Tries the usual WebDAV endpoints of the Murena account and returns the first that answers 200/207. */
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
                        "HTTP $code: app password rejected (invalid or revoked?). " +
                            "Sign in again to generate a new one."
                    )
                }
            } catch (e: AuthException) {
                throw e
            } catch (e: IOException) {
                last = e
                LogFile.log(TAG, "PROPFIND $base -> error ${e.message}")
            }
        }
        throw IOException(
            "No WebDAV endpoint reachable on $serverUrl" +
                (last?.let { " (${it.message})" } ?: "")
        )
    }

    /** WebDAV base of a public link: /public.php/webdav/ (the share token is the identifier). */
    fun publicBase(serverUrl: String): String = "$serverUrl/public.php/webdav/"

    /**
     * Creates an editable public share via the OCS API (shareType=3, permissions=15 =
     * read 1 + update 2 + create 4 + delete 8), optional link password.
     * Returns the public token, used in the findme://join#... link and as Basic Auth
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
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS share HTTP ${resp.code} : ${body.take(200)}")
            }
            try {
                val data = JSONObject(body).getJSONObject("ocs").getJSONObject("data")
                return OcsShare(token = data.getString("token"), id = data.optLong("id"))
            } catch (e: Exception) {
                throw IOException("Unreadable OCS response")
            }
        }
    }
}
