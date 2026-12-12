package io.github.vipemee.hopmap.sync

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * F6 / F10: the cheap seal of the two small files shared with the paired desktop viewer: the watch
 * request (`watch.req`, viewer to phone) and the status answer (`status.sealed`, phone to viewer).
 * Contract: docs/WATCH-REQUEST.md section 2.1. The viewer passphrase is already 256 bits of randomness,
 * so no slow key derivation is needed (HKDF-SHA256 + AES-256-GCM); a fresh nonce per file.
 *
 * ```
 * key  = HKDF-SHA256(ikm = UTF-8(passphrase), salt = "HopMap-watch-v1", info = "<file>|<deviceId>", 32)
 * file = "HMW1" || kind (1 byte) || nonce (12) || AES-256-GCM(key, nonce, plaintext, aad = "HMW1" || kind || deviceId)
 * ```
 */
object WatchSeal {

    const val KIND_REQUEST: Byte = 1
    const val KIND_STATUS: Byte = 2
    private val MAGIC = "HMW1".toByteArray(Charsets.US_ASCII)
    private const val NONCE_LEN = 12
    private const val TAG_BITS = 128

    fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(32) else salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    private fun fileOf(kind: Byte) = if (kind == KIND_REQUEST) "watch.req" else "status.sealed"

    private fun key(passphrase: String, kind: Byte, deviceId: String): SecretKeySpec =
        SecretKeySpec(
            hkdfSha256(
                passphrase.toByteArray(Charsets.UTF_8),
                "HopMap-watch-v1".toByteArray(Charsets.UTF_8),
                "${fileOf(kind)}|$deviceId".toByteArray(Charsets.UTF_8),
                32,
            ),
            "AES",
        )

    private fun aad(kind: Byte, deviceId: String): ByteArray = MAGIC + byteArrayOf(kind) + deviceId.toByteArray(Charsets.US_ASCII)

    fun seal(kind: Byte, plaintext: ByteArray, passphrase: String, deviceId: String, nonce: ByteArray = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }): ByteArray {
        require(nonce.size == NONCE_LEN)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key(passphrase, kind, deviceId), GCMParameterSpec(TAG_BITS, nonce))
        c.updateAAD(aad(kind, deviceId))
        return MAGIC + byteArrayOf(kind) + nonce + c.doFinal(plaintext)
    }

    /** The plaintext, or null for anything that is not a valid file of this [kind] for this device and passphrase. */
    fun open(file: ByteArray, kind: Byte, passphrase: String, deviceId: String): ByteArray? {
        if (file.size < MAGIC.size + 1 + NONCE_LEN + 16) return null
        if (!file.copyOfRange(0, MAGIC.size).contentEquals(MAGIC) || file[MAGIC.size] != kind) return null
        return try {
            val nonce = file.copyOfRange(MAGIC.size + 1, MAGIC.size + 1 + NONCE_LEN)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(passphrase, kind, deviceId), GCMParameterSpec(TAG_BITS, nonce))
            c.updateAAD(aad(kind, deviceId))
            c.doFinal(file, MAGIC.size + 1 + NONCE_LEN, file.size - (MAGIC.size + 1 + NONCE_LEN))
        } catch (e: Exception) {
            null
        }
    }
}
