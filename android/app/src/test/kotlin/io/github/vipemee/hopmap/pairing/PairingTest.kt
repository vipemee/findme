package io.github.vipemee.hopmap.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test
import java.security.KeyPairGenerator

class PairingTest {

    private fun phoneIdentity(): Pair<String, String> {
        val kp = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        return Pair(
            java.util.Base64.getEncoder().encodeToString(kp.private.encoded),
            java.util.Base64.getEncoder().encodeToString(kp.public.encoded),
        )
    }

    /** Wire format is the RAW 32-byte X25519 public key, like the viewer sends/expects. */
    private fun rawPub(x509B64: String): String {
        val enc = java.util.Base64.getDecoder().decode(x509B64)
        return java.util.Base64.getEncoder().encodeToString(enc.copyOfRange(enc.size - 32, enc.size))
    }

    @Test
    fun `payload roundtrip - correct code decrypts, wrong code fails`() {
        val (priv, pub) = phoneIdentity()
        val file = Pairing.encryptPayloadForPhone(rawPub(pub), "s3cret-passphrase", "123456", 10_000, nowMs = 1_000_000L, ttlSec = 600)
        // The file must not contain the passphrase or the code in clear.
        assertEquals(false, file.toString().contains("s3cret-passphrase"))
        assertEquals(false, file.toString().contains("123456"))
        // Correct code → passphrase recovered.
        assertEquals("s3cret-passphrase", Pairing.decryptPayload(file, priv, "123456", maxIter = 1_000_000))
        // Wrong code → GCM tag failure.
        try {
            Pairing.decryptPayload(file, priv, "654321", maxIter = 1_000_000)
            fail("wrong code must not decrypt")
        } catch (expected: Exception) {
        }
    }

    @Test
    fun `huge claimed iterations are clamped - fast clean failure, no hang`() {
        val (priv, pub) = phoneIdentity()
        val file = Pairing.encryptPayloadForPhone(rawPub(pub), "pass", "000000", 10_000, nowMs = 1L, ttlSec = 60)
        file.put("iter", 999_999_999) // malicious file: would mean ~10^9 KDF iterations
        val t0 = System.currentTimeMillis()
        try {
            Pairing.decryptPayload(file, priv, "000000", maxIter = 1_000_000)
            fail("clamped iterations must not match the original key")
        } catch (expected: Exception) {
        }
        // Clamped to 1M iterations: must return quickly, not run 10^9.
        assertEquals(true, System.currentTimeMillis() - t0 < 20_000)
    }
}
