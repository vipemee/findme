package org.findme.app.mls

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Round-trip seal/unseal de la clé scellée — le format doit rester identique à celui
 * attendu par la webapp (viewer/src/decrypt.js + viewer/test/seal-format.test.js) :
 * "FNDMKEY1" || salt(16) || iv(12) || AES-256-GCM, PBKDF2-HMAC-SHA256 600 000 itérations.
 */
class SealedKeyTest {

    @Test
    fun `seal puis unseal rend l'état initial`() {
        val state = "ETAT-MLS-FICTIF".toByteArray(Charsets.UTF_8)
        val sealed = SealedKey.seal(state, "ma-phrase-secrete")
        // magic + sel + iv en tête
        assertEquals("FNDMKEY1", String(sealed.copyOfRange(0, 8), Charsets.US_ASCII))
        assertArrayEquals(state, SealedKey.unseal(sealed, "ma-phrase-secrete"))
    }

    @Test
    fun `mauvaise phrase de passe échoue`() {
        val sealed = SealedKey.seal(byteArrayOf(1, 2, 3), "bonne-phrase")
        assertThrows(Exception::class.java) {
            SealedKey.unseal(sealed, "mauvaise-phrase")
        }
    }

    @Test
    fun `deux seal successifs diffèrent (sel et iv aléatoires)`() {
        val a = SealedKey.seal(byteArrayOf(1, 2, 3), "phrase")
        val b = SealedKey.seal(byteArrayOf(1, 2, 3), "phrase")
        assert(a.contentEquals(b).not())
    }
}
