package io.github.vipemee.hopmap.auth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A1-13: the sign-in WebView only navigates within the server's domain (+ user extras). */
class LoginHostTest {

    private fun ok(host: String?, extra: List<String> = emptyList()) =
        LoginFlowActivity.isAllowedLoginHost(host, "murena.io", extra)

    @Test
    fun `server domain and its subdomains are allowed`() {
        assertTrue(ok("murena.io"))
        assertTrue(ok("accounts.murena.io"))
        assertTrue(ok("ACCOUNTS.Murena.IO"))
        assertTrue(LoginFlowActivity.isAllowedLoginHost("sso.example.org", "cloud.example.org", emptyList()))
    }

    @Test
    fun `other hosts are blocked, including look-alikes`() {
        assertFalse(ok("evil.com"))
        assertFalse(ok("murena.io.evil.com"))
        assertFalse(ok("evilmurena.io"))
        assertFalse(ok(null))
        assertFalse(ok(""))
    }

    @Test
    fun `user extras allow exact hosts and suffixes`() {
        assertTrue(ok("id.provider.net", listOf("id.provider.net")))
        assertFalse(ok("other.provider.net", listOf("id.provider.net")))
        assertTrue(ok("a.provider.net", listOf(".provider.net")))
        assertTrue(ok("provider.net", listOf(".provider.net")))
        assertFalse(ok("provider.net.evil.com", listOf(".provider.net")))
    }
}
