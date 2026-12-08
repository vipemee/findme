package io.github.vipemee.hopmap.mls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Full MLS round-trip of [MlsKmpEngine] (two engines = two members):
 * group creation, KeyPackage, Welcome, join, cross encryption/decryption,
 * state persistence/restore, revocation by epoch (the excluded member can no longer decrypt).
 */
class MlsKmpEngineTest {

    private fun newMemberId(): String = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Test
    fun fullRoundTrip_createJoinEncryptDecryptRemove() {
        val groupId = newMemberId()
        val aliceId = newMemberId()
        val bobId = newMemberId()

        // Alice creates the group (epoch 0) and publishes her KeyPackage.
        val alice = MlsKmpEngine()
        val created = alice.createGroup(groupId, aliceId)
        assertEquals(groupId, alice.groupId)
        assertEquals(0L, alice.epoch)
        assertTrue(created.keyPackage.isNotEmpty())

        // Bob prepares his join (KeyPackage); Alice adds him -> Welcome + Commit.
        val bob = MlsKmpEngine()
        val bobKp = bob.prepareJoin(bobId)
        val add = alice.addMember(bobKp)
        assertTrue(add.welcome.isNotEmpty())
        assertTrue(add.commit.isNotEmpty())
        assertEquals(1L, alice.epoch)

        // Bob joins via the Welcome (which already carries the new epoch); the relayed Commit
        // is for members already present (here: reprocessed = expected error, ignored by the app).
        bob.joinGroup(add.welcome)
        assertEquals(groupId, bob.groupId)
        assertEquals(1L, alice.epoch) // commit() merged locally on the sender side
        assertEquals(1L, bob.epoch)
        try {
            alice.processRelayedMessage(add.commit)
        } catch (e: Exception) {
            // "Commit epoch 0 doesn't match current epoch 1": normal, GroupSync ignores these cases
        }

        // Cross encryption: each member decrypts what the other encrypted.
        val msgA = "position-alice".toByteArray()
        val msgB = "position-bob".toByteArray()
        assertEquals("position-alice", String(bob.decryptApplicationMessage(alice.encryptApplicationMessage(msgA))))
        assertEquals("position-bob", String(alice.decryptApplicationMessage(bob.encryptApplicationMessage(msgB))))

        // Persistence: Alice's state restored from exportState().
        val alice2 = MlsKmpEngine()
        alice2.importState(alice.exportState())
        assertEquals(groupId, alice2.groupId)
        assertEquals(1L, alice2.epoch)
        assertEquals("position-bob", String(alice2.decryptApplicationMessage(bob.encryptApplicationMessage(msgB))))

        // Revocation: Alice removes Bob -> removal commit (epoch 2); Bob applies it via the relay.
        // (Bob, excluded, CANNOT derive the new epoch: he stays at epoch 1 but loses access.)
        val removeCommit = alice.removeMember(bobId)
        bob.processRelayedMessage(removeCommit)
        assertEquals(2L, alice.epoch) // commit() merged locally on the sender side

        // Bob (excluded) can no longer decrypt Alice's new messages.
        val afterRemove = alice.encryptApplicationMessage("secret".toByteArray())
        try {
            bob.decryptApplicationMessage(afterRemove)
            fail("Bob, excluded, must no longer be able to decrypt")
        } catch (e: Exception) {
            // expected
        }
        // Alice still decrypts.
        assertEquals("position-alice", String(alice.decryptApplicationMessage(alice.encryptApplicationMessage(msgA))))
    }

    @Test
    fun stateRestore_thenDecryptOwnMessage() {
        // Replays the loadMembers scenario: config encrypted at creation, then state restored
        // in a new engine, then decryption.
        val groupId = newMemberId()
        val aliceId = newMemberId()
        val alice = MlsKmpEngine()
        val created = alice.createGroup(groupId, aliceId)
        val configCipher = alice.encryptApplicationMessage("{\"name\":\"test\"}".toByteArray())
        val savedState = alice.exportState()

        val restored = MlsKmpEngine()
        restored.importState(savedState)
        assertEquals(groupId, restored.groupId)
        // DOCUMENTED mls-kmp LIMITATION: sentKeys (keys sent by oneself) are not
        // persisted in the exported TLS state → a self-encrypted message from BEFORE exportState
        // is NOT decryptable after restore. The app works around this via local caches
        // (SecureStore : own_last_position_json, group_config_json).
        try {
            restored.decryptApplicationMessage(configCipher)
            fail("mls-kmp: the pre-restore own message should be unreadable (sentKeys in memory only)")
        } catch (e: Exception) {
            // expected
        }
        // A message encrypted AFTER restore works both ways.
        val c2 = restored.encryptApplicationMessage("hello".toByteArray())
        assertEquals("hello", String(restored.decryptApplicationMessage(c2)))
    }

    /** Engine whose persister keeps the last persisted state in [box] (stands in for SecureStore). */
    private fun persisted(box: Array<ByteArray?>) = MlsKmpEngine(persister = { box[0] = it })

    @Test
    fun relayedCommitIsPersisted_restartResumesAtNewEpoch() {
        val groupId = newMemberId()
        val aliceId = newMemberId()
        val bobId = newMemberId()
        val carolId = newMemberId()
        val alice = MlsKmpEngine()
        alice.createGroup(groupId, aliceId)

        val bobBox = arrayOfNulls<ByteArray>(1)
        val bob = persisted(bobBox)
        val addBob = alice.addMember(bob.prepareJoin(bobId))
        bob.joinGroup(addBob.welcome)
        assertEquals(1L, bob.epoch)
        assertTrue("join must persist the state", bobBox[0] != null)

        // Alice adds Carol -> epoch 2; Bob applies the relayed commit.
        val carol = MlsKmpEngine()
        val addCarol = alice.addMember(carol.prepareJoin(carolId))
        bob.processRelayedMessage(addCarol.commit)
        assertEquals(2L, bob.epoch)

        // "Restart": Bob comes back from the PERSISTED state only, without re-processing.
        val bobRestarted = MlsKmpEngine()
        bobRestarted.importState(bobBox[0]!!)
        assertEquals(2L, bobRestarted.epoch)
        val msg = alice.encryptApplicationMessage("after-commit".toByteArray())
        assertEquals("after-commit", String(bobRestarted.decryptApplicationMessage(msg)))
    }

    @Test
    fun senderRatchetIsPersisted_noGenerationReuseAfterRestart() {
        val groupId = newMemberId()
        val aliceBox = arrayOfNulls<ByteArray>(1)
        val alice = persisted(aliceBox)
        alice.createGroup(groupId, newMemberId())
        val bob = MlsKmpEngine()
        val add = alice.addMember(bob.prepareJoin(newMemberId()))
        bob.joinGroup(add.welcome)

        val m1 = alice.encryptApplicationMessage("m1".toByteArray())
        // "Restart" from the state persisted right after m1 was encrypted.
        val aliceRestarted = MlsKmpEngine()
        aliceRestarted.importState(aliceBox[0]!!)
        val m2 = aliceRestarted.encryptApplicationMessage("m2".toByteArray())
        // With a stale state, m2 would reuse m1's generation (same key/nonce) and Bob would
        // reject it as already consumed.
        assertEquals("m1", String(bob.decryptApplicationMessage(m1)))
        assertEquals("m2", String(bob.decryptApplicationMessage(m2)))
    }

    @Test
    fun welcomeForAnotherGroupIsRefused_thenTheRightOneIsAccepted() {
        val invitedGroup = newMemberId()
        val attackerGroup = newMemberId()
        val bob = MlsKmpEngine()
        val bobKp = bob.prepareJoin(newMemberId())

        val attacker = MlsKmpEngine()
        attacker.createGroup(attackerGroup, newMemberId())
        val rogueWelcome = attacker.addMember(bobKp).welcome
        try {
            bob.joinGroup(rogueWelcome, expectedGroupId = invitedGroup)
            fail("a Welcome for another group must be refused")
        } catch (e: SecurityException) {
            // expected
        }
        assertEquals(null, bob.groupId) // no state replaced

        val admin = MlsKmpEngine()
        admin.createGroup(invitedGroup, newMemberId())
        bob.joinGroup(admin.addMember(bobKp).welcome, expectedGroupId = invitedGroup)
        assertEquals(invitedGroup, bob.groupId)
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val groupId = newMemberId()
        val alice = MlsKmpEngine()
        alice.createGroup(groupId, newMemberId())
        val blob = alice.encryptApplicationMessage("hello".toByteArray())
        blob[blob.size - 1] = (blob[blob.size - 1] + 1).toByte()
        try {
            alice.decryptApplicationMessage(blob)
            fail("A tampered ciphertext must be rejected (AEAD)")
        } catch (e: Exception) {
            assertNotEquals(null, e)
        }
    }

    /** Three members: Alice (creator), Bob, Carol. Returns the engines and ids. */
    private fun threeMembers(): Triple<List<MlsKmpEngine>, List<String>, String> {
        val groupId = newMemberId()
        val ids = listOf(newMemberId(), newMemberId(), newMemberId())
        val alice = MlsKmpEngine().also { it.createGroup(groupId, ids[0]) }
        val bob = MlsKmpEngine()
        val addBob = alice.addMember(bob.prepareJoin(ids[1]))
        bob.joinGroup(addBob.welcome)
        val carol = MlsKmpEngine()
        val addCarol = alice.addMember(carol.prepareJoin(ids[2]))
        carol.joinGroup(addCarol.welcome)
        bob.processRelayedMessage(addCarol.commit)
        return Triple(listOf(alice, bob, carol), ids, groupId)
    }

    @Test
    fun decryptReportsTheAuthenticatedSender() {
        val (e, ids) = threeMembers()
        val (alice, bob, carol) = e
        assertEquals(ids[1], alice.decryptWithSender(bob.encryptApplicationMessage("b".toByteArray())).senderId)
        assertEquals(ids[2], bob.decryptWithSender(carol.encryptApplicationMessage("c".toByteArray())).senderId)
        assertEquals(ids[0], carol.decryptWithSender(alice.encryptApplicationMessage("a".toByteArray())).senderId)
    }

    @Test
    fun aMemberCannotPassItsMessageOffAsAnotherMembers() {
        val (e, ids) = threeMembers()
        val (alice, bob, carol) = e
        // Carol writes a fake position into Bob's file pos/<bob>.bin: the sender says Carol.
        val forged = carol.encryptApplicationMessage("{\"fake\":true}".toByteArray())
        val dec = alice.decryptWithSender(forged)
        assertNotEquals(ids[1], dec.senderId)
        assertEquals(ids[2], dec.senderId)
        // The same check GroupSync applies before accepting pos/<bob>.bin.
        assertTrue(!dec.senderId.equals(ids[1], ignoreCase = true))
    }

    @Test
    fun configRewrittenByANonCreatorIsRefused() {
        val (e, ids, groupId) = threeMembers()
        val (alice, bob, carol) = e
        fun config(createdBy: String) = GroupConfig(
            groupId = groupId, name = "family", retentionDays = 30,
            createdBy = createdBy, createdAt = "2026-12-07T00:00:00.000Z",
        ).toJson().toByteArray()

        // Genuine config from the creator: accepted.
        assertEquals("family", GroupRepository.decryptConfig(bob, alice.encryptApplicationMessage(config(ids[0])), knownCreator = null).name)
        // Carol rewrites config.bin keeping createdBy = Alice: the sender gives her away.
        expectSecurityException { GroupRepository.decryptConfig(bob, carol.encryptApplicationMessage(config(ids[0])), null) }
        // Carol claims to be the creator: refused when the creator is already known.
        expectSecurityException { GroupRepository.decryptConfig(bob, carol.encryptApplicationMessage(config(ids[2])), knownCreator = ids[0]) }
    }


    @Test
    fun onlyTheCreatorCanChangeMembership() {
        val (e, _) = threeMembers()
        val (alice, bob, carol) = e
        // Carol (not the admin) tries to add a device of her own: refused, wherever the check fires.
        val daveKp = MlsKmpEngine().prepareJoin(newMemberId())
        val refused = try {
            val r = carol.addMember(daveKp)
            alice.processRelayedMessage(r.commit)
            false
        } catch (ex: Exception) {
            val chain = generateSequence<Throwable>(ex) { it.cause }.joinToString(" | ") { it.message ?: "" }
            assertTrue(chain, chain.contains("non-admin"))
            true
        }
        assertTrue(refused)
        assertEquals(3, alice.memberIds().size)
        // The creator still can.
        val ok = alice.addMember(MlsKmpEngine().prepareJoin(newMemberId()))
        bob.processRelayedMessage(ok.commit)
        assertEquals(4, bob.memberIds().size)
    }

    @Test
    fun safetyNumbersAndGroupCodeMatchAcrossMembers() {
        val (e, ids) = threeMembers()
        val (alice, bob, carol) = e
        val carolKeySeenByAlice = alice.memberSignatureKeys().getValue(ids[2])
        val carolKeySeenByBob = bob.memberSignatureKeys().getValue(ids[2])
        assertEquals(SafetyNumbers.of(ids[2], carolKeySeenByAlice), SafetyNumbers.of(ids[2], carolKeySeenByBob))
        assertNotEquals(SafetyNumbers.of(ids[1], bob.memberSignatureKeys().getValue(ids[1])), SafetyNumbers.of(ids[2], carolKeySeenByBob))
        val codes = e.map { SafetyNumbers.groupCheckCode(it.epochAuthenticator()!!) }.toSet()
        assertEquals(1, codes.size)
        assertTrue(Regex("[0-9]{3} [0-9]{3} [0-9]{3}").matches(codes.first()))
        assertTrue(Regex("([0-9]{5} ){5}[0-9]{5}").matches(SafetyNumbers.of(ids[0], alice.memberSignatureKeys().getValue(ids[0]))))
        // Key change detection: first sight is remembered, a different key later is flagged.
        val (none, known) = SafetyNumbers.detectChanges(alice.memberSignatureKeys(), emptyMap())
        assertTrue(none.isEmpty())
        val (changed, _) = SafetyNumbers.detectChanges(mapOf(ids[2] to ByteArray(32)), known)
        assertEquals(setOf(ids[2]), changed)
        assertNotEquals(null, carol)
    }
    private fun expectSecurityException(block: () -> Unit) {
        try {
            block()
            fail("expected a SecurityException")
        } catch (expected: SecurityException) {
        }
    }
}
