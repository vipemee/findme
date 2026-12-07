package io.github.vipemee.hopmap.mls

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Authenticated join requests (work plan A1-4).
 *
 * Every member of a group can write `keypackages/` in the shared folder, and Nextcloud reports the
 * FOLDER owner as the owner of every file in it (not the uploader), so neither the file name
 * (a hash of the account) nor WebDAV metadata proves who published a KeyPackage. A malicious
 * member could publish their own KeyPackage under an invitee's name and be added a second time,
 * or take the invitee's place.
 *
 * Fix: the admin generates one random secret per invitee and puts it ONLY in that invitee's
 * invitation link (sent by e-mail from the admin's own mail app; never written to the group
 * folder). The joiner publishes `MAGIC || HMAC-SHA256(k, label || groupId || accountHash ||
 * keyPackage) || keyPackage`; the admin approves only a request whose tag verifies with the secret
 * of that very invitee. Other members never saw the secret, so they cannot forge a request.
 */
object JoinAuth {

    private val MAGIC = "HMJ1".toByteArray(Charsets.US_ASCII)
    private val LABEL = "HopMap-join-v1".toByteArray(Charsets.US_ASCII)
    private const val TAG_LEN = 32

    /** A fresh per-invitee secret (128 bits, base64url without padding). */
    fun newSecret(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also { SecureRandom().nextBytes(it) })

    private fun tag(secret: String, groupId: String, accountHash: String, keyPackage: ByteArray): ByteArray {
        val key = Base64.getUrlDecoder().decode(secret)
        require(key.size == 16) { "invalid invitation secret" }
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            update(LABEL)
            update(0)
            update(groupId.lowercase().toByteArray(Charsets.UTF_8))
            update(0)
            update(accountHash.lowercase().toByteArray(Charsets.UTF_8))
            update(0)
            doFinal(keyPackage)
        }
    }

    /** Joiner: the file to publish in keypackages/<accountHash>.bin. */
    fun seal(secret: String, groupId: String, accountHash: String, keyPackage: ByteArray): ByteArray =
        MAGIC + tag(secret, groupId, accountHash, keyPackage) + keyPackage

    /**
     * Admin: the KeyPackage if [file] carries a valid tag for this invitee's [secret], else null
     * (unauthenticated file, wrong secret, other group or other account name, tampering).
     */
    fun open(secret: String, groupId: String, accountHash: String, file: ByteArray): ByteArray? {
        if (file.size <= MAGIC.size + TAG_LEN) return null
        if (!file.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) return null
        val tag = file.copyOfRange(MAGIC.size, MAGIC.size + TAG_LEN)
        val kp = file.copyOfRange(MAGIC.size + TAG_LEN, file.size)
        val expected = runCatching { tag(secret, groupId, accountHash, kp) }.getOrNull() ?: return null
        return if (MessageDigest.isEqual(tag, expected)) kp else null
    }
}
