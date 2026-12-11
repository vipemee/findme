package io.github.vipemee.hopmap.util

import okhttp3.Interceptor
import okhttp3.Response

/**
 * F1-3: counts every HTTP request by kind (method + coarse category) and its body sizes.
 * Only the method and a category derived from the path are kept: no URL, no account name.
 * Bytes in come from the Content-Length header (0 when the server streams without one).
 */
class UsageInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val req = chain.request()
        val kind = UsageStats.httpKind(req.method, req.url.encodedPath)
        val out = try { req.body?.contentLength() ?: 0L } catch (_: Exception) { 0L }
        return try {
            val resp = chain.proceed(req)
            UsageStats.global.httpRequest(kind, out, resp.body?.contentLength() ?: 0L)
            resp
        } catch (e: java.io.IOException) {
            UsageStats.global.httpRequest("$kind(failed)", out, 0L)
            throw e
        }
    }
}
