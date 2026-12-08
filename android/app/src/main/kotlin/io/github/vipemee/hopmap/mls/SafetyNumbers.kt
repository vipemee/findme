package io.github.vipemee.hopmap.mls

import java.security.MessageDigest

/**
 * Out-of-band verification (work plan A1-8), Signal-style:
 *
 * - **Safety number** of a member = digits derived from SHA-256(label || memberId || MLS
 *   signature key). Two people compare, in person or on a call, the number each phone shows for
 *   the same member: equal numbers mean the server did not slip another key into the group.
 * - **Group check code** = digits of the RFC 9420 epoch authenticator: every member at the same
 *   epoch shows the same code; a different code means a split or tampered group.
 * - **Key change**: the first key seen for a member is remembered (trust on first use); a
 *   different key later raises a warning until the user re-verifies.
 */
object SafetyNumbers {

    private val LABEL = "HopMap-safety-v1".toByteArray(Charsets.US_ASCII)

    /** 30 digits in 6 groups of 5, e.g. "04821 99310 …". */
    fun of(memberIdHex: String, signatureKey: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").run {
            update(LABEL)
            update(memberIdHex.lowercase().toByteArray(Charsets.US_ASCII))
            update(0)
            digest(signatureKey)
        }
        return (0 until 6).joinToString(" ") { i -> digits(h, i * 5, 5, 5) }
    }

    /** Short fingerprint of a key, stored to detect a later key change. */
    fun keyFingerprint(signatureKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(signatureKey).copyOf(16).joinToString("") { "%02x".format(it) }

    /** 9 digits from the epoch authenticator, "123 456 789". */
    fun groupCheckCode(epochAuthenticator: ByteArray): String {
        val h = MessageDigest.getInstance("SHA-256").run { update(LABEL); digest(epochAuthenticator) }
        val d = digits(h, 0, 5, 9)
        return "${d.substring(0, 3)} ${d.substring(3, 6)} ${d.substring(6)}"
    }

    /** [count] decimal digits from [len] bytes at [off] (big-endian, modulo 10^count). */
    private fun digits(h: ByteArray, off: Int, len: Int, count: Int): String {
        var v = 0L
        for (i in off until off + len) v = (v shl 8) or (h[i].toLong() and 0xff)
        var mod = 1L
        repeat(count) { mod *= 10 }
        return "%0${count}d".format(v % mod)
    }

    /**
     * Compares the current keys with the remembered fingerprints. Returns the memberIds whose key
     * CHANGED, and the updated map (new members added; changed ones kept at the OLD value until
     * the user accepts the change, so the warning persists).
     */
    fun detectChanges(current: Map<String, ByteArray>, known: Map<String, String>): Pair<Set<String>, Map<String, String>> {
        val changed = mutableSetOf<String>()
        val updated = known.toMutableMap()
        for ((id, key) in current) {
            val fp = keyFingerprint(key)
            val old = known[id]
            if (old == null) updated[id] = fp else if (old != fp) changed += id
        }
        return changed to updated
    }
}
