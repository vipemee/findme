package io.github.vipemee.hopmap.sync

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/** A tiny in-memory WebDAV server behind an OkHttp interceptor (GET, PUT with If-Match / If-None-Match, MKCOL, PROPFIND, DELETE). */
class FakeDav(val base: String = "https://dav.test/remote.php/dav/files/u/HopMap/solo/m") {
    val files = LinkedHashMap<String, ByteArray>()
    private val etags = HashMap<String, String>()
    val folders = LinkedHashSet<String>()
    val requests = ArrayList<String>() // "METHOD path -> code"

    /** Forces a status for a GET of a path (null = normal behaviour). */
    var forceGet: (String) -> Int? = { null }

    /** Runs once before the PUT of a path is processed (simulates another writer). */
    var beforePut: ((String) -> Unit)? = null
    private var etagCounter = 0

    private val rootPath = java.net.URI(base).path

    init {
        folders += rootPath
        folders += "$rootPath/hist"
    }

    fun path(rel: String) = "$rootPath/$rel"
    fun url(rel: String) = "$base/$rel"
    fun put(rel: String, body: String) {
        files[path(rel)] = body.toByteArray()
        etags[path(rel)] = "\"e${++etagCounter}\""
    }
    fun count(method: String) = requests.count { it.startsWith("$method ") }

    fun client(): OkHttpClient = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val req = chain.request()
        val p = req.url.encodedPath
        val resp = handle(req, p)
        requests += "${req.method} $p -> ${resp.code}"
        resp
    }).build()

    private fun resp(req: Request, code: Int, body: ByteArray = ByteArray(0), etag: String? = null): Response =
        Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
            .apply { if (etag != null) header("ETag", etag) }
            .body(body.toResponseBody("application/octet-stream".toMediaType())).build()

    private fun handle(req: Request, p: String): Response = when (req.method) {
        "GET" -> {
            val forced = forceGet(p)
            when {
                forced != null -> resp(req, forced)
                files.containsKey(p) && req.header("If-None-Match") != null && req.header("If-None-Match") == etags[p] -> resp(req, 304, ByteArray(0), etags[p])
                files.containsKey(p) -> resp(req, 200, files[p]!!, etags[p])
                else -> resp(req, 404)
            }
        }
        "PUT" -> {
            beforePut?.let { hook -> beforePut = null; hook(p) }
            val parent = p.substringBeforeLast('/')
            val ifNone = req.header("If-None-Match")
            val ifMatch = req.header("If-Match")
            val buf = okio.Buffer().also { req.body?.writeTo(it) }.readByteArray()
            when {
                parent !in folders -> resp(req, 409)
                ifNone == "*" && files.containsKey(p) -> resp(req, 412)
                ifMatch != null && (!files.containsKey(p) || etags[p] != ifMatch) -> resp(req, 412)
                else -> {
                    val created = !files.containsKey(p)
                    files[p] = buf
                    etags[p] = "\"e${++etagCounter}\""
                    resp(req, if (created) 201 else 204)
                }
            }
        }
        "MKCOL" -> if (p.trimEnd('/') in folders) resp(req, 405) else { folders += p.trimEnd('/'); resp(req, 201) }
        "DELETE" -> {
            val q = p.trimEnd('/')
            files.keys.removeAll { it == q || it.startsWith("$q/") }
            folders.removeAll { it == q || it.startsWith("$q/") }
            resp(req, 204)
        }
        "PROPFIND" -> {
            val q = p.trimEnd('/')
            if (q !in folders) resp(req, 404) else {
                val sb = StringBuilder("<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">")
                fun entry(href: String, coll: Boolean, et: String?) {
                    sb.append("<d:response><d:href>").append(href).append("</d:href><d:propstat><d:prop>")
                    if (et != null) sb.append("<d:getetag>").append(et).append("</d:getetag>")
                    if (coll) sb.append("<d:resourcetype><d:collection/></d:resourcetype>") else sb.append("<d:resourcetype/>")
                    sb.append("</d:prop></d:propstat></d:response>")
                }
                entry("$q/", true, null)
                for (f in folders) if (f != q && f.startsWith("$q/") && !f.removePrefix("$q/").contains('/')) entry("$f/", true, null)
                for (f in files.keys) if (f.startsWith("$q/") && !f.removePrefix("$q/").contains('/')) entry(f, false, etags[f])
                sb.append("</d:multistatus>")
                resp(req, 207, sb.toString().toByteArray())
            }
        }
        else -> resp(req, 405)
    }
}
