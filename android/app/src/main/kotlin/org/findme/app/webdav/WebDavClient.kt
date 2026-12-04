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
        private const val USER_AGENT = "FindMe/0.1 (Android; WebDAV)"

        /** App context set at startup (FindMeApp) so the HTTP timeout can be a user setting. */
        var appContext: android.content.Context? = null

        private fun timeoutMs(): Long =
            appContext?.let { org.findme.app.auth.SecureStore.loadDavHttpTimeoutMs(it) } ?: 20_000L

        /** Mounted group share in a member's tree: …/files/<login>/<128-bit hex groupId>/… */
        private val GROUP_MOUNT_P = Pattern.compile("/files/[^/]+/[0-9a-f]{32}(/.*)?/?")

        fun defaultHttp(): OkHttpClient {
            val t = timeoutMs()
            return OkHttpClient.Builder()
                .connectTimeout(t, TimeUnit.MILLISECONDS)
                .readTimeout(t, TimeUnit.MILLISECONDS)
                .writeTimeout(t, TimeUnit.MILLISECONDS)
                .build()
        }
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

    /** A share received by the current account (OCS GET .../shares?shared_with_me=true). */
    data class SharedWithMe(
        val id: Long,
        val uidOwner: String,
        val path: String,        // source path on the owner's side, e.g. /FindMe/<groupId>
        val fileTarget: String,  // mount point in OUR files tree, e.g. /<groupId>
        val permissions: Int,
    )

    /** A share created BY this account (OCS GET .../shares?path=...). */
    data class OutgoingShare(
        val id: Long,
        val shareType: Int,      // 0 = user, 3 = public link
        val shareWith: String,   // user login/e-mail for shareType=0
        val path: String,
    )

    /**
     * Client-side confinement guard: a Murena app password is account-wide (Nextcloud has no
     * per-folder app password — server-side limitation), so FindMe enforces the boundary
     * itself. Every WebDAV URL must be either under /FindMe/ in the owner's tree, or a mounted
     * group share (…/files/<login>/<32-hex groupId>…, resolved from /FindMe/<groupId> by
     * GroupRepository.resolveSharedGroupRoot), or a bare endpoint root (connectivity probing
     * by findAccountBase). Anything else throws before any network call.
     */
    private fun guardPath(url: String) {
        val path = try { java.net.URI(url).path ?: "" } catch (e: Exception) { "" }
        val isFindMeTree = path.contains("/FindMe")
        val isGroupMount = GROUP_MOUNT_P.matcher(path).matches()
        // Bare endpoint roots: connectivity probing (remote.php) + legacy public-link roots
        // (public.php, token-gated by the server).
        val isBareEndpoint = path.matches(Regex("/remote\\.php/(webdav|dav/files/[^/]+)/?")) ||
            path.matches(Regex("/public\\.php/webdav(/.*)?"))
        if (!isFindMeTree && !isGroupMount && !isBareEndpoint) {
            throw SecurityException("FindMe refuses to touch a path outside its own folder: $path")
        }
    }

    /** Same confinement for OCS share targets (path parameter). */
    private fun guardOcsPath(path: String) {
        if (!path.startsWith("/FindMe/")) {
            throw SecurityException("FindMe refuses to share a path outside /FindMe/: $path")
        }
    }

    /** PROPFIND — authenticated connectivity test. Returns the HTTP code. */
    @Throws(IOException::class)
    fun propfind(url: String, creds: DavCredentials, depth: Int = 0): Int {
        guardPath(url)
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
        guardPath(folderUrl)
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
        guardPath(folderUrl)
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
        guardPath(fileUrl)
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
        guardPath(fileUrl)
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
        guardPath(url)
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
        guardOcsPath(path)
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

    /**
     * Creates a USER share via the OCS API (shareType=0, shareWith = the member's Murena
     * e-mail/login, permissions=15 = read+update+create+delete). The server then exposes the
     * folder ONLY to that account — this is what cryptographically binds a joiner to the
     * e-mail the admin declared (unlike a public link, where anyone with the token can write).
     */
    @Throws(IOException::class)
    fun createUserShare(
        serverUrl: String,
        account: DavCredentials.Account,
        path: String,
        shareWith: String,
        permissions: Int = 15,
    ): OcsShare {
        guardOcsPath(path)
        val url = "$serverUrl/ocs/v2.php/apps/files_sharing/api/v1/shares"
        val form = FormBody.Builder()
            .add("path", path)
            .add("shareType", "0")
            .add("shareWith", shareWith.trim().lowercase())
            .add("permissions", permissions.toString())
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
            LogFile.log(TAG, "OCS POST shares (user) path=$path shareWith=$shareWith -> ${resp.code}")
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS share HTTP ${resp.code} : ${body.take(200)}")
            }
            try {
                val meta = JSONObject(body).getJSONObject("ocs").getJSONObject("meta")
                if (meta.optString("status") == "failure") {
                    val msg = meta.optString("message", body.take(200))
                    if (msg.contains("valid account", ignoreCase = true)) {
                        throw IOException(
                            "No Murena account «$shareWith» on this server — the member must have " +
                                "an account there, and you must enter exactly their Murena login."
                        )
                    }
                    throw IOException("OCS share refused: $msg")
                }
                // shareType=0 returns no public token; id identifies the share.
                val data = JSONObject(body).getJSONObject("ocs").getJSONObject("data")
                return OcsShare(token = data.optString("token").ifEmpty { "" }, id = data.optLong("id"))
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw IOException("Unreadable OCS response")
            }
        }
    }

    /**
     * Lists the shares received by this account (OCS GET .../shares?shared_with_me=true).
     * Used by a member to locate a group folder shared to them by the admin.
     */
    @Throws(IOException::class)
    fun listSharesWithMe(serverUrl: String, account: DavCredentials.Account): List<SharedWithMe> {
        val url = "$serverUrl/ocs/v2.php/apps/files_sharing/api/v1/shares?shared_with_me=true&format=json"
        val req = Request.Builder()
            .url(url)
            .get()
            .header("OCS-APIRequest", "true")
            .header("Accept", "application/json")
            .header("Authorization", account.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS shares HTTP ${resp.code} : ${body.take(200)}")
            }
            val data = JSONObject(body).getJSONObject("ocs").getJSONArray("data")
            val out = mutableListOf<SharedWithMe>()
            for (i in 0 until data.length()) {
                val s = data.getJSONObject(i)
                out.add(
                    SharedWithMe(
                        id = s.optLong("id"),
                        uidOwner = s.optString("uid_owner"),
                        path = s.optString("path"),
                        fileTarget = s.optString("file_target"),
                        permissions = s.optInt("permissions"),
                    )
                )
            }
            return out
        }
    }

    /** Lists the shares created by this account, optionally filtered by path (OCS GET .../shares?path=...). */
    @Throws(IOException::class)
    fun listOutgoingShares(serverUrl: String, account: DavCredentials.Account, path: String? = null): List<OutgoingShare> {
        var url = "$serverUrl/ocs/v2.php/apps/files_sharing/api/v1/shares?format=json"
        if (path != null) {
            url += "&path=${java.net.URLEncoder.encode(path, StandardCharsets.UTF_8.name())}"
        }
        val req = Request.Builder()
            .url(url)
            .get()
            .header("OCS-APIRequest", "true")
            .header("Accept", "application/json")
            .header("Authorization", account.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS shares HTTP ${resp.code} : ${body.take(200)}")
            }
            val data = JSONObject(body).getJSONObject("ocs").getJSONArray("data")
            val out = mutableListOf<OutgoingShare>()
            for (i in 0 until data.length()) {
                val s = data.getJSONObject(i)
                out.add(
                    OutgoingShare(
                        id = s.optLong("id"),
                        shareType = s.optInt("share_type"),
                        shareWith = s.optString("share_with"),
                        path = s.optString("path"),
                    )
                )
            }
            return out
        }
    }

    /** An account suggested by the server's share autocomplete (OCS core/autocomplete/get). */
    data class AccountSuggestion(val uid: String, val label: String)

    /**
     * Resolves a free-text query (e-mail or login) to existing accounts on the server.
     * The OCS share API (shareType=0) only accepts an existing uid — on Murena the uid is
     * NOT necessarily the e-mail address — so the admin-entered text is resolved through
     * this endpoint before sharing.
     */
    @Throws(IOException::class)
    fun autocompleteAccounts(serverUrl: String, account: DavCredentials.Account, query: String): List<AccountSuggestion> {
        var url = "$serverUrl/ocs/v2.php/core/autocomplete/get?format=json&limit=8" +
            "&search=${java.net.URLEncoder.encode(query, StandardCharsets.UTF_8.name())}" +
            "&itemType=&shareTypes[]=0"
        val req = Request.Builder()
            .url(url)
            .get()
            .header("OCS-APIRequest", "true")
            .header("Accept", "application/json")
            .header("Authorization", account.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS autocomplete HTTP ${resp.code} : ${body.take(200)}")
            }
            val data = JSONObject(body).getJSONObject("ocs").getJSONArray("data")
            val out = mutableListOf<AccountSuggestion>()
            for (i in 0 until data.length()) {
                val s = data.getJSONObject(i)
                if (s.optString("source") == "users") {
                    out.add(AccountSuggestion(uid = s.getString("id"), label = s.optString("label")))
                }
            }
            return out
        }
    }

    /** Revokes a share created by this account (OCS DELETE .../shares/<id>) — e.g. when a member is excluded. */
    @Throws(IOException::class)
    fun deleteShare(serverUrl: String, account: DavCredentials.Account, shareId: Long) {
        val url = "$serverUrl/ocs/v2.php/apps/files_sharing/api/v1/shares/$shareId"
        val req = Request.Builder()
            .url(url)
            .delete()
            .header("OCS-APIRequest", "true")
            .header("Accept", "application/json")
            .header("Authorization", account.authHeader)
            .header("User-Agent", USER_AGENT)
            .build()
        http.newCall(req).execute().use { resp ->
            val body = resp.body?.string() ?: ""
            LogFile.log(TAG, "OCS DELETE shares/$shareId -> ${resp.code}")
            if (resp.code == 401 || resp.code == 403) {
                throw AuthException("HTTP ${resp.code}: app password rejected.")
            }
            if (resp.code !in 200..299) {
                throw IOException("OCS delete share HTTP ${resp.code} : ${body.take(200)}")
            }
        }
    }
}
