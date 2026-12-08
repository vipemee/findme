package io.github.vipemee.hopmap.mls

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
 * (HopMapApp restores via [importState]). The join bundle (KeyPackage private keys)
 * is kept in memory between [prepareJoin] and [joinGroup].
 */
class MlsKmpEngine(
    /**
     * Called with the exported state after EVERY state-changing call (epoch change, sender
     * ratchet advance), still under the engine lock — so a restart never resumes at an old
     * epoch (stuck members, lost commits) nor re-uses a sender-ratchet generation (AES-GCM
     * key/nonce reuse). Must persist synchronously. Null = not persisted (tests, transient).
     */
    @Volatile var persister: ((ByteArray) -> Unit)? = null,
) : MlsEngine {

    private var group: MlsGroup? = null
    private var lastPersisted: ByteArray? = null

    /** Persists the current state (caller holds the lock). A failure is logged, never thrown. */
    private fun persist() {
        val p = persister ?: return
        val g = group ?: return
        try {
            val state = g.saveState().encodeTls()
            // Skip the (encrypted, synchronous) disk write when nothing changed.
            if (lastPersisted?.contentEquals(state) == true) return
            p(state)
            lastPersisted = state
        } catch (e: Exception) {
            io.github.vipemee.hopmap.util.LogFile.log("MlsKmpEngine", "state persist failed: ${e.message}")
        }
    }
    private var identity: ByteArray? = null
    private var pendingBundle: KeyPackageBundle? = null

    override val groupId: String?
        get() = group?.groupId?.let { hexEncode(it) }

    override val epoch: Long
        get() = group?.epoch ?: 0L

    @Synchronized
    override fun createGroup(groupId: String, memberId: String): CreatedGroup {
        identity = hexDecode(memberId)
        val g = MlsGroup.create(identity = identity!!, groupId = hexDecode(groupId), policy = AdminOnlyMembershipPolicy)
        group = g
        // Creator's KeyPackage, signed with the group signature key (persisted in saveState).
        val bundle = g.createKeyPackage(identity!!, g.saveState().signingPrivateKey)
        persist()
        return CreatedGroup(state = exportState(), keyPackage = bundle.keyPackage.toTlsBytes())
    }

    @Synchronized
    override fun prepareJoin(memberId: String): ByteArray {
        identity = hexDecode(memberId)
        val bundle = MlsGroup.createKeyPackage(identity!!, AdminOnlyMembershipPolicy)
        pendingBundle = bundle
        return bundle.keyPackage.toTlsBytes()
    }

    @Synchronized
    override fun joinGroup(welcome: ByteArray, expectedGroupId: String?): ByteArray {
        val bundle = pendingBundle ?: throw IllegalStateException("call prepareJoin() first")
        val g = MlsGroup.processWelcome(welcome, bundle, AdminOnlyMembershipPolicy)
        // A1-5: anyone who can write in mls/ could drop a Welcome for THEIR own group; accept
        // only the group named by the invitation, before it replaces any state (bundle kept).
        val gid = hexEncode(g.groupId)
        if (expectedGroupId != null && !gid.equals(expectedGroupId, ignoreCase = true)) {
            throw SecurityException("Welcome for an unexpected group (${gid.take(8)}…), refused")
        }
        group = g
        pendingBundle = null
        persist()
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
        persist()
        return AddMemberResult(
            welcome = result.welcomeBytes ?: throw IllegalStateException("Commit without Welcome"),
            commit = result.framedCommitBytes,
        )
    }

    @Synchronized
    override fun processRelayedMessage(message: ByteArray) {
        val g = group ?: throw IllegalStateException("No group")
        g.processMessage(message)
        // Saved BEFORE returning: the caller marks the message's ETag as processed only after
        // this call succeeds, so "processed" always implies "state on disk".
        persist()
    }

    @Synchronized
    override fun removeMember(memberId: String): ByteArray {
        val g = group ?: throw IllegalStateException("No group")
        val leafIndex = g.members().firstOrNull { g.memberIdentityHex(it.first) == memberId }?.first
            ?: throw IllegalArgumentException("Unknown member: $memberId")
        g.proposeRemove(leafIndex)
        val commit = g.commit().framedCommitBytes
        persist()
        return commit
    }

    @Synchronized
    override fun memberIds(): List<String> {
        val g = group ?: return emptyList()
        return g.members().mapNotNull { g.memberIdentityHex(it.first) }
    }

    @Synchronized
    override fun memberSignatureKeys(): Map<String, ByteArray> {
        val g = group ?: return emptyMap()
        return g.members().mapNotNull { (leaf, node) ->
            g.memberIdentityHex(leaf)?.let { it to node.signatureKey }
        }.toMap()
    }

    @Synchronized
    override fun epochAuthenticator(): ByteArray? = group?.epochAuthenticator

    @Synchronized
    override fun encryptApplicationMessage(plaintext: ByteArray): ByteArray {
        val ct = group!!.encrypt(plaintext)
        // The sender ratchet advanced: persist before the ciphertext leaves, so a restart can
        // never encrypt again with the same generation (key/nonce reuse).
        persist()
        return ct
    }

    @Synchronized
    override fun decryptWithSender(ciphertext: ByteArray): Decrypted {
        val g = group!!
        val msg = try {
            g.decrypt(ciphertext)
        } catch (e: Exception) {
            // Position/config written in a former epoch: fallback to retained epochs.
            try {
                g.decryptFormerEpoch(ciphertext)
            } catch (e2: Exception) {
                // Keep the FIRST failure: the former-epoch error alone is misleading.
                throw IllegalStateException("${e.message} (former epoch: ${e2.message})", e)
            }
        }
        // Receiver ratchets advance too (consumed generations are deleted).
        persist()
        // Sender = identity at the sender's leaf. For a former epoch the leaf is resolved in the
        // CURRENT tree: if that leaf was since reused by someone else, the caller's identity check
        // fails and the (stale) message is dropped, never mis-attributed.
        return Decrypted(msg.content, runCatching { g.memberIdentityHex(msg.senderLeafIndex) }.getOrNull())
    }

    @Synchronized
    override fun exportState(): ByteArray {
        return group!!.saveState().encodeTls()
    }

    @Synchronized
    override fun importState(state: ByteArray) {
        group = MlsGroup.restore(MlsGroupState.decodeTls(state), AdminOnlyMembershipPolicy)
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
