package io.github.vipemee.hopmap.mls

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Sealed key seal/unseal round-trip — the format must stay identical to the one
 * expected by the webapp (src/decrypt.js + test/seal-format.test.js in the vipemee/hopmap-viewer repo):
 * "FNDMKEY1" || salt(16) || iv(12) || AES-256-GCM, PBKDF2-HMAC-SHA256 600,000 iterations.
 */
class SealedKeyTest {

    @Test
    fun `seal then unseal returns the initial state`() {
        val state = "FICTIONAL-MLS-STATE".toByteArray(Charsets.UTF_8)
        val sealed = SealedKey.seal(state, "my-secret-passphrase")
        // magic + salt + iv at the start
        assertEquals("FNDMKEY1", String(sealed.copyOfRange(0, 8), Charsets.US_ASCII))
        assertArrayEquals(state, SealedKey.unseal(sealed, "my-secret-passphrase"))
    }

    @Test
    fun `wrong passphrase fails`() {
        val sealed = SealedKey.seal(byteArrayOf(1, 2, 3), "good-passphrase")
        assertThrows(Exception::class.java) {
            SealedKey.unseal(sealed, "wrong-passphrase")
        }
    }

    @Test
    fun `two successive seals differ (random salt and iv)`() {
        val a = SealedKey.seal(byteArrayOf(1, 2, 3), "phrase")
        val b = SealedKey.seal(byteArrayOf(1, 2, 3), "phrase")
        assert(a.contentEquals(b).not())
    }
}
