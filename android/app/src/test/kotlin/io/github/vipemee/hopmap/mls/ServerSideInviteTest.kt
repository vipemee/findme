package io.github.vipemee.hopmap.mls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerSideInviteTest {
    private val gid = "0123456789abcdef0123456789abcdef"

    @Test fun roundTripKeepsSecretAndInviterButNotTheGroupName() {
        val secret = JoinAuth.newSecret()
        val invite = InviteLink.parse(GroupRepository.serverSideInvite(gid, secret, "alice"))!!
        assertEquals(gid, invite.groupId)
        assertEquals(secret, invite.joinSecret)
        assertEquals("alice", invite.inviter)
        assertNull(invite.groupName)
    }
}
