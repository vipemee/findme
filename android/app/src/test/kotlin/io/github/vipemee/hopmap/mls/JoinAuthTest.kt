package io.github.vipemee.hopmap.mls

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A1-4: join requests authenticated by the per-invitee secret; A1-7 invite link fields. */
class JoinAuthTest {

    private val group = "0123456789abcdef0123456789abcdef"
    private val alice = "a".repeat(64)
    private val mallory = "b".repeat(64)
    private val kp = ByteArray(300) { it.toByte() }

    @Test
    fun `genuine request opens with the invitee secret`() {
        val k = JoinAuth.newSecret()
        assertArrayEquals(kp, JoinAuth.open(k, group, alice, JoinAuth.seal(k, group, alice, kp)))
    }

    @Test
    fun `forged, replayed or tampered requests are refused`() {
        val kAlice = JoinAuth.newSecret()
        val kMallory = JoinAuth.newSecret()
        // Another member (with their own invitation secret) publishes under Alice's name.
        assertNull(JoinAuth.open(kAlice, group, alice, JoinAuth.seal(kMallory, group, alice, kp)))
        // An unauthenticated (old-format) KeyPackage.
        assertNull(JoinAuth.open(kAlice, group, alice, kp))
        // Alice's genuine file copied under another name or into another group.
        val sealed = JoinAuth.seal(kAlice, group, alice, kp)
        assertNull(JoinAuth.open(kAlice, group, mallory, sealed))
        assertNull(JoinAuth.open(kAlice, "f".repeat(32), alice, sealed))
        // Key package swapped behind a valid tag.
        val swapped = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertNull(JoinAuth.open(kAlice, group, alice, swapped))
        // Truncated file.
        assertNull(JoinAuth.open(kAlice, group, alice, sealed.copyOf(20)))
    }

    @Test
    fun `invite link carries secret, inviter and name, and rejects bad input`() {
        val k = JoinAuth.newSecret()
        val link = InviteLink.build(group, null, joinSecret = k, inviter = "alice", groupName = "Famille & amis")
        val inv = InviteLink.parse(link)!!
        assertEquals(group, inv.groupId)
        assertEquals(k, inv.joinSecret)
        assertEquals("alice", inv.inviter)
        assertEquals("Famille & amis", inv.groupName)
        // Old link without secret: parsed, but no secret (the join is then refused).
        assertNull(InviteLink.parse(InviteLink.build(group))!!.joinSecret)
        // Group id that is not 32 hex: refused (it goes into WebDAV paths).
        assertNull(InviteLink.parse("hopmap://join#group=../../Documents"))
        // Malformed secret: ignored.
        assertNull(InviteLink.parse("hopmap://join#group=$group&k=short")!!.joinSecret)
    }
}
