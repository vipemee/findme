package io.github.vipemee.hopmap.util

import io.github.vipemee.hopmap.util.FriendlyError.Kind
import org.junit.Assert.assertEquals
import org.junit.Test

class FriendlyErrorTest {

    @Test
    fun commonFailuresAreClassified() {
        assertEquals(Kind.OFFLINE, FriendlyError.kindOf(java.io.IOException("x", java.net.UnknownHostException("murena.io"))))
        assertEquals(Kind.TIMEOUT, FriendlyError.kindOf(java.net.SocketTimeoutException("timeout")))
        assertEquals(Kind.AUTH, FriendlyError.kindOf(java.io.IOException("PROPFIND -> 401")))
        assertEquals(Kind.NOT_FOUND, FriendlyError.kindOf(java.io.IOException("GET failed: 404")))
        assertEquals(Kind.SERVER, FriendlyError.kindOf(java.io.IOException("PUT -> 503")))
        assertEquals(Kind.SECURITY, FriendlyError.kindOf(SecurityException("Welcome for an unexpected group")))
        assertEquals(Kind.OTHER, FriendlyError.kindOf(IllegalStateException("boom")))
        // A number inside a longer token is not a status code.
        assertEquals(Kind.OTHER, FriendlyError.kindOf(IllegalStateException("id 14041 bad")))
    }
}
