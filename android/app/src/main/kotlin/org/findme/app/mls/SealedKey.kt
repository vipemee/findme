package org.findme.app.mls

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Clé de déchiffrement « scellée » (modèle Nextcloud E2E) : l'état MLS du groupe solo est
 * chiffré avec une clé dérivée d'une phrase de passe choisie par l'utilisateur, puis publié
 * dans le dossier WebDAV (`FindMe/solo/keystore.sealed`). La phrase n'est jamais transmise
 * ni stockée : elle est re-saisie sur chaque appareil (ex. la webapp locale sur PC).
 *
 * Format (identique côté navigateur, voir viewer/src/decrypt.js) :
 * ```
 * "FNDMKEY1" (8 octets) || salt (16) || iv (12) || ciphertext AES-256-GCM (tag en suffixe)
 * clé = PBKDF2-HMAC-SHA256(phrase, salt, 600 000 itérations, 32 octets)
 * ```
 * Ne JAMAIS utiliser le mot de passe d'application WebDAV comme phrase : il transite sur le
 * serveur (header Basic) et pourrait être testé hors ligne contre la clé scellée.
 */
object SealedKey {

    private const val MAGIC = "FNDMKEY1"
    private const val ITERATIONS = 600_000
    private const val KEY_LEN_BITS = 256
    private const val SALT_LEN = 16
    private const val IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    /** Scelle l'état MLS avec la phrase de passe. */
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

    /** Ouvre une clé scellée (test/local) — lève une exception si la phrase est fausse. */
    fun unseal(sealed: ByteArray, passphrase: String): ByteArray {
        require(sealed.size > MAGIC.length + SALT_LEN + IV_LEN) { "clé scellée trop courte" }
        require(String(sealed.copyOfRange(0, MAGIC.length), Charsets.US_ASCII) == MAGIC) { "magic inconnu" }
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
