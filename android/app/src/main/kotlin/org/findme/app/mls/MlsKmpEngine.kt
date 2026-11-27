package org.findme.app.mls

import com.vitorpamplona.mls.codec.TlsSerializable
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.messages.KeyPackageBundleCodec

/**
 * Moteur MLS concret : [mls-kmp](https://github.com/vitorpamplona/mls-kmp)
 * (`com.vitorpamplona.mls:mls`) — implémentation RFC 9420 100 % Kotlin (stdlib + crypto-kmp,
 * aucune lib native), testée en interop avec OpenMLS et ts-mls (vecteurs RFC 9420), donc
 * interopérable avec la web app V2 (MLS-TS).
 *
 * Choix documenté (ADR 6 mise à jour) : OpenMLS n'est pas distribué en artifact Kotlin
 * consommable et aucun toolchain Rust/NDK n'est disponible ici ; mls-kmp offre le même
 * standard (RFC 9420) en pur Kotlin.
 *
 * Un seul groupe actif à la fois (MVP). L'identité MLS d'un membre = son memberId (16 octets),
 * donc `memberIdentityHex` == memberId. Non thread-safe côté lib : méthodes synchronisées ici.
 *
 * L'état du groupe (`MlsGroupState.encodeTls()`) est persisté chiffré via SecureStore
 * (FindMeApp restaure via [importState]). Le bundle de jointure (clés privées du KeyPackage)
 * est gardé en mémoire entre [prepareJoin] et [joinGroup].
 */
class MlsKmpEngine : MlsEngine {

    private var group: MlsGroup? = null
    private var identity: ByteArray? = null
    private var pendingBundle: KeyPackageBundle? = null

    override val groupId: String?
        get() = group?.groupId?.let { hexEncode(it) }

    override val epoch: Long
        get() = group?.epoch ?: 0L

    @Synchronized
    override fun createGroup(groupId: String, memberId: String): CreatedGroup {
        identity = hexDecode(memberId)
        val g = MlsGroup.create(identity = identity!!, groupId = hexDecode(groupId))
        group = g
        // KeyPackage du créateur, signée par la clé de signature du groupe (persistée dans saveState).
        val bundle = g.createKeyPackage(identity!!, g.saveState().signingPrivateKey)
        return CreatedGroup(state = exportState(), keyPackage = bundle.keyPackage.toTlsBytes())
    }

    @Synchronized
    override fun prepareJoin(memberId: String): ByteArray {
        identity = hexDecode(memberId)
        val bundle = MlsGroup.createKeyPackage(identity!!, MlsGroupPolicy.Permissive)
        pendingBundle = bundle
        return bundle.keyPackage.toTlsBytes()
    }

    @Synchronized
    override fun joinGroup(welcome: ByteArray): ByteArray {
        val bundle = pendingBundle ?: throw IllegalStateException("prepareJoin() d'abord")
        group = MlsGroup.processWelcome(welcome, bundle, MlsGroupPolicy.Permissive)
        pendingBundle = null
        return exportState()
    }

    @Synchronized
    override fun exportKeyPackage(): ByteArray {
        val g = group ?: throw IllegalStateException("Pas de groupe")
        return g.createKeyPackage(identity!!, g.saveState().signingPrivateKey).keyPackage.toTlsBytes()
    }

    @Synchronized
    override fun addMember(keyPackage: ByteArray): AddMemberResult {
        val g = group ?: throw IllegalStateException("Pas de groupe")
        g.proposeAdd(keyPackage)
        val result = g.commit()
        return AddMemberResult(
            welcome = result.welcomeBytes ?: throw IllegalStateException("Commit sans Welcome"),
            commit = result.framedCommitBytes,
        )
    }

    @Synchronized
    override fun processRelayedMessage(message: ByteArray) {
        val g = group ?: throw IllegalStateException("Pas de groupe")
        g.processMessage(message)
    }

    @Synchronized
    override fun removeMember(memberId: String): ByteArray {
        val g = group ?: throw IllegalStateException("Pas de groupe")
        val leafIndex = g.members().firstOrNull { g.memberIdentityHex(it.first) == memberId }?.first
            ?: throw IllegalArgumentException("Membre inconnu: $memberId")
        g.proposeRemove(leafIndex)
        return g.commit().framedCommitBytes
    }

    @Synchronized
    override fun encryptApplicationMessage(plaintext: ByteArray): ByteArray {
        return group!!.encrypt(plaintext)
    }

    @Synchronized
    override fun decryptApplicationMessage(ciphertext: ByteArray): ByteArray {
        val g = group!!
        return try {
            g.decrypt(ciphertext).content
        } catch (e: Exception) {
            // Position/config écrite à une époque antérieure : repli sur les époques retenues.
            g.decryptFormerEpoch(ciphertext).content
        }
    }

    @Synchronized
    override fun exportState(): ByteArray {
        return group!!.saveState().encodeTls()
    }

    @Synchronized
    override fun importState(state: ByteArray) {
        group = MlsGroup.restore(MlsGroupState.decodeTls(state), MlsGroupPolicy.Permissive)
    }

    /** Bundle de jointure sérialisé (clés privées) — à persister chiffré si la jointure est interrompue. */
    @Synchronized
    fun exportPendingBundle(): ByteArray? = pendingBundle?.let { KeyPackageBundleCodec.encode(it) }

    @Synchronized
    fun importPendingBundle(bytes: ByteArray) {
        pendingBundle = KeyPackageBundleCodec.decode(bytes)
    }

    private companion object {
        fun hexDecode(s: String): ByteArray {
            require(s.length % 2 == 0) { "hex invalide" }
            return ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        }

        fun hexEncode(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    }
}
