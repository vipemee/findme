package io.github.vipemee.hopmap.mls

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * "Sealed" decryption key (Nextcloud E2E model): the solo group's MLS state is
 * encrypted with a key derived from a passphrase chosen by the user, then published
 * in the WebDAV folder (`HopMap/solo/keystore.sealed`). The passphrase is never transmitted
 * or stored: it is re-entered on each device (e.g. the local webapp on PC).
 *
 * Format (identical in the browser, see src/decrypt.js in the vipemee/hopmap-viewer repo):
 * ```
 * "FNDMKEY1" (8 bytes) || salt (16) || iv (12) || ciphertext AES-256-GCM (tag en suffixe)
 * key = PBKDF2-HMAC-SHA256(passphrase, salt, 600,000 iterations, 32 bytes)
 * ```
 * NEVER use the WebDAV app password as the passphrase: it transits on the
 * server (Basic header) and could be tested offline against the sealed key.
 */
object SealedKey {

    private const val MAGIC = "FNDMKEY1"
    private const val ITERATIONS = 600_000
    private const val KEY_LEN_BITS = 256
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    /** Seals the MLS state with the passphrase. */
    fun seal(state: ByteArray, passphrase: String): ByteArray {
        val salt = ByteArray(SALT_LEN).also { SecureRandom().nextBytes(it) }
        val iv = ByteArray(IV_LEN).also { SecureRandom().nextBytes(it) }
        val key = deriveKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ct = cipher.doFinal(state)
        val buf = ByteArray(MAGIC.length + SALT_LEN + IV_LEN + ct.size)
        var o = 0
        MAGIC.toByteArray(Charsets.US_ASCII).also { System.arraycopy(it, 0, buf, o, it.size); o += it.size }
        System.arraycopy(salt, 0, buf, o, SALT_LEN); o += SALT_LEN
        System.arraycopy(iv, 0, buf, o, IV_LEN); o += IV_LEN
        System.arraycopy(ct, 0, buf, o, ct.size)
        return buf
    }

    /** Opens a sealed key (test/local) — throws if the passphrase is wrong. */
    fun unseal(sealed: ByteArray, passphrase: String): ByteArray {
        require(sealed.size > MAGIC.length + SALT_LEN + IV_LEN) { "sealed key too short" }
        require(String(sealed.copyOfRange(0, MAGIC.length), Charsets.US_ASCII) == MAGIC) { "unknown magic" }
        val salt = sealed.copyOfRange(MAGIC.length, MAGIC.length + SALT_LEN)
        val iv = sealed.copyOfRange(MAGIC.length + SALT_LEN, MAGIC.length + SALT_LEN + IV_LEN)
        val ct = sealed.copyOfRange(MAGIC.length + SALT_LEN + IV_LEN, sealed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt), GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ct)
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, KEY_LEN_BITS)
        val skf = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        return SecretKeySpec(skf.generateSecret(spec).encoded, "AES")
    }
}
