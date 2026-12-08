package io.github.vipemee.hopmap.util

import android.content.Context
import io.github.vipemee.hopmap.R

/**
 * A4-9 / A4-12: a short, plain-language reason for an error, instead of a raw exception
 * message (stack-trace jargon, URLs). The raw message stays in the diagnostic log.
 */
object FriendlyError {

    /** Category of [e], JVM-testable (no Android resources involved). */
    enum class Kind { OFFLINE, TIMEOUT, AUTH, NOT_FOUND, SERVER, SECURITY, OTHER }

    fun kindOf(e: Throwable): Kind {
        val chain = generateSequence(e) { it.cause }.toList()
        val msg = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
        return when {
            chain.any { it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException } -> Kind.OFFLINE
            chain.any { it is java.net.SocketTimeoutException || it is java.io.InterruptedIOException } -> Kind.TIMEOUT
            chain.any { it is SecurityException } -> Kind.SECURITY
            Regex("\\b401\\b|\\b403\\b|unauthori[sz]ed|forbidden").containsMatchIn(msg) -> Kind.AUTH
            Regex("\\b404\\b|not found").containsMatchIn(msg) -> Kind.NOT_FOUND
            Regex("\\b5\\d\\d\\b").containsMatchIn(msg) -> Kind.SERVER
            else -> Kind.OTHER
        }
    }

    fun message(context: Context, e: Throwable): String = context.getString(
        when (kindOf(e)) {
            Kind.OFFLINE -> R.string.err_offline
            Kind.TIMEOUT -> R.string.err_timeout
            Kind.AUTH -> R.string.err_auth
            Kind.NOT_FOUND -> R.string.err_not_found
            Kind.SERVER -> R.string.err_server
            Kind.SECURITY -> R.string.err_security
            Kind.OTHER -> R.string.err_other
        },
    )
}

/** Shorthand for activities. */
fun Context.friendlyError(e: Throwable): String = FriendlyError.message(this, e)
