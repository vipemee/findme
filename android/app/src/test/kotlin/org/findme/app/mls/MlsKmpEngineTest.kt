package org.findme.app.mls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Round-trip MLS complet de [MlsKmpEngine] (deux moteurs = deux membres) :
 * création de groupe, KeyPackage, Welcome, jointure, chiffrement/déchiffrement croisé,
 * persistance/restauration d'état, révocation par époque (l'exclu ne peut plus déchiffrer).
 */
class MlsKmpEngineTest {

    private fun newMemberId(): String = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
        .joinToString("") { "%02x".format(it) }

    @Test
    fun fullRoundTrip_createJoinEncryptDecryptRemove() {
        val groupId = newMemberId()
        val aliceId = newMemberId()
        val bobId = newMemberId()

        // Alice crée le groupe (epoch 0) et publie sa KeyPackage.
        val alice = MlsKmpEngine()
        val created = alice.createGroup(groupId, aliceId)
        assertEquals(groupId, alice.groupId)
        assertEquals(0L, alice.epoch)
        assertTrue(created.keyPackage.isNotEmpty())

        // Bob prépare sa jointure (KeyPackage) ; Alice l'ajoute -> Welcome + Commit.
        val bob = MlsKmpEngine()
        val bobKp = bob.prepareJoin(bobId)
        val add = alice.addMember(bobKp)
        assertTrue(add.welcome.isNotEmpty())
        assertTrue(add.commit.isNotEmpty())
        assertEquals(1L, alice.epoch)

        // Bob rejoint via le Welcome (qui porte déjà la nouvelle époque) ; le Commit relayé
        // sert aux membres déjà présents (ici: reprocessé = erreur attendue, ignorée côté app).
        bob.joinGroup(add.welcome)
        assertEquals(groupId, bob.groupId)
        assertEquals(1L, alice.epoch) // commit() a fusionné localement côté émetteur
        assertEquals(1L, bob.epoch)
        try {
            alice.processRelayedMessage(add.commit)
        } catch (e: Exception) {
            // "Commit epoch 0 doesn't match current epoch 1" : normal, GroupSync ignore ces cas
        }

        // Chiffrement croisé : chaque membre déchiffre ce que l'autre a chiffré.
        val msgA = "position-alice".toByteArray()
        val msgB = "position-bob".toByteArray()
        assertEquals("position-alice", String(bob.decryptApplicationMessage(alice.encryptApplicationMessage(msgA))))
        assertEquals("position-bob", String(alice.decryptApplicationMessage(bob.encryptApplicationMessage(msgB))))

        // Persistance : restauration de l'état d'Alice depuis exportState().
        val alice2 = MlsKmpEngine()
        alice2.importState(alice.exportState())
        assertEquals(groupId, alice2.groupId)
        assertEquals(1L, alice2.epoch)
        assertEquals("position-bob", String(alice2.decryptApplicationMessage(bob.encryptApplicationMessage(msgB))))

        // Révocation : Alice exclut Bob -> commit de retrait (epoch 2) ; Bob l'applique via le relais.
        // (Bob, exclu, ne peut PAS dériver la nouvelle époque : il reste à l'epoch 1 mais perd l'accès.)
        val removeCommit = alice.removeMember(bobId)
        bob.processRelayedMessage(removeCommit)
        assertEquals(2L, alice.epoch) // commit() a fusionné localement côté émetteur

        // Bob (exclu) ne peut plus déchiffrer les nouveaux messages d'Alice.
        val afterRemove = alice.encryptApplicationMessage("secret".toByteArray())
        try {
            bob.decryptApplicationMessage(afterRemove)
            fail("Bob exclu ne doit plus pouvoir déchiffrer")
        } catch (e: Exception) {
            // attendu
        }
        // Alice, elle, déchiffre toujours.
        assertEquals("position-alice", String(alice.decryptApplicationMessage(alice.encryptApplicationMessage(msgA))))
    }

    @Test
    fun stateRestore_thenDecryptOwnMessage() {
        // Reprend le scénario loadMembers : config chiffré à la création, puis restauration
        // de l'état persisté dans un nouveau moteur, puis déchiffrement.
        val groupId = newMemberId()
        val aliceId = newMemberId()
        val alice = MlsKmpEngine()
        val created = alice.createGroup(groupId, aliceId)
        val configCipher = alice.encryptApplicationMessage("{\"name\":\"test\"}".toByteArray())
        val savedState = alice.exportState()

        val restored = MlsKmpEngine()
        restored.importState(savedState)
        assertEquals(groupId, restored.groupId)
        // LIMITATION DOCUMENTÉE de mls-kmp : les sentKeys (clés envoyées par soi-même) ne sont
        // pas persistées dans l'état TLS exporté → un message propre chiffré AVANT exportState
        // n'est PAS déchiffrable après restauration. L'app travaille autour via des caches locaux
        // (SecureStore : own_last_position_json, group_config_json).
        try {
            restored.decryptApplicationMessage(configCipher)
            fail("mls-kmp: le message propre pré-restauration devrait être illisible (sentKeys mémoire seulement)")
        } catch (e: Exception) {
            // attendu
        }
        // Un message chiffré APRÈS restauration, lui, fonctionne dans les deux sens.
        val c2 = restored.encryptApplicationMessage("hello".toByteArray())
        assertEquals("hello", String(restored.decryptApplicationMessage(c2)))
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
            fail("Un ciphertext modifié doit être rejeté (AEAD)")
        } catch (e: Exception) {
            assertNotEquals(null, e)
        }
    }
}
