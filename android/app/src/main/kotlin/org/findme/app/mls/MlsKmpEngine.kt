package org.findme.app.mls

import com.vitorpamplona.mls.codec.TlsSerializable
import com.vitorpamplona.mls.group.MlsGroup
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.MlsGroupState
import com.vitorpamplona.mls.messages.KeyPackageBundle
import com.vitorpamplona.mls.messages.KeyPackageBundleCodec

/**
 * Concrete MLS engine: [mls-kmp](https://github.com/vitorpamplona/mls-kmp)
 * (`com.vitorpamplona.mls:mls`) — 100% Kotlin RFC 9420 implementation (stdlib + crypto-kmp,
 * no native lib), tested in interop with OpenMLS and ts-mls (RFC 9420 vectors), hence
 * interoperable with the V2 web app (MLS-TS).
 *
 * Documented choice (ADR 6 update): OpenMLS is not distributed as a consumable Kotlin artifact
 * and no Rust/NDK toolchain is available here; mls-kmp offers the same
 * standard (RFC 9420) in pure Kotlin.
 *
 * One active group at a time (MVP). A member's MLS identity = their memberId (16 bytes),
 * so `memberIdentityHex` == memberId. Not thread-safe on the lib side: methods synchronized here.
 *
 * The group state (`MlsGroupState.encodeTls()`) is persisted encrypted via SecureStore
 * (FindMeApp restores via [importState]). The join bundle (KeyPackage private keys)
 * is kept in memory between [prepareJoin] and [joinGroup].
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
        // Creator's KeyPackage, signed with the group signature key (persisted in saveState).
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
        val bundle = pendingBundle ?: throw IllegalStateException("call prepareJoin() first")
        group = MlsGroup.processWelcome(welcome, bundle, MlsGroupPolicy.Permissive)
        pendingBundle = null
        return exportState()
    }

    @Synchronized
    override fun exportKeyPackage(): ByteArray {
        val g = group ?: throw IllegalStateException("No group")
        return g.createKeyPackage(identity!!, g.saveState().signingPrivateKey).keyPackage.toTlsBytes()
    }

    @Synchronized
    override fun addMember(keyPackage: ByteArray): AddMemberResult {
        val g = group ?: throw IllegalStateException("No group")
        g.proposeAdd(keyPackage)
        val result = g.commit()
        return AddMemberResult(
            welcome = result.welcomeBytes ?: throw IllegalStateException("Commit without Welcome"),
            commit = result.framedCommitBytes,
        )
    }

    @Synchronized
    override fun processRelayedMessage(message: ByteArray) {
        val g = group ?: throw IllegalStateException("No group")
        g.processMessage(message)
    }

    @Synchronized
    override fun removeMember(memberId: String): ByteArray {
        val g = group ?: throw IllegalStateException("No group")
        val leafIndex = g.members().firstOrNull { g.memberIdentityHex(it.first) == memberId }?.first
            ?: throw IllegalArgumentException("Unknown member: $memberId")
        g.proposeRemove(leafIndex)
        return g.commit().framedCommitBytes
    }

    @Synchronized
    override fun memberIds(): List<String> {
        val g = group ?: return emptyList()
        return g.members().mapNotNull { g.memberIdentityHex(it.first) }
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
            // Position/config written in a former epoch: fallback to retained epochs.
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

    /** Serialized join bundle (private keys) — to persist encrypted if the join is interrupted. */
    @Synchronized
    fun exportPendingBundle(): ByteArray? = pendingBundle?.let { KeyPackageBundleCodec.encode(it) }

    @Synchronized
    fun importPendingBundle(bytes: ByteArray) {
        pendingBundle = KeyPackageBundleCodec.decode(bytes)
    }

    private companion object {
        fun hexDecode(s: String): ByteArray {
            require(s.length % 2 == 0) { "invalid hex" }
            return ByteArray(s.length / 2) { i -> s.substring(2 * i, 2 * i + 2).toInt(16).toByte() }
        }

        fun hexEncode(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    }
}
