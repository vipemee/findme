package org.findme.app.mls

/**
 * MLS engine (RFC 9420) — single interface through which all blobs written to the
 * WebDAV backend (config.bin, mls/, pos/, hist/) and all application messages
 * (GeoJSON positions, config) pass. The server only sees encrypted blobs (zero-knowledge).
 *
 * Implementation: [MlsKmpEngine] (mls-kmp, `com.vitorpamplona.mls:mls`) — pure-Kotlin RFC 9420,
 * interoperable with MLS-TS (web V2) and OpenMLS because MLS is standardized (ADR 6).
 *
 * As long as [MlsEngines.engine] is not set (at startup, FindMeApp plugs it in),
 *   [MlsEngines.get] throws [MlsEngineUnavailableException] and NO content is written in
 *   cleartext: group creation fails cleanly before touching the server.
 */
interface MlsEngine {

    val groupId: String?
    val epoch: Long

    /** Creates the MLS group locally (epoch 0). Returns the state to persist + the KeyPackage. */
    fun createGroup(groupId: String, memberId: String): CreatedGroup

    /** Generates the MLS KeyPackage to publish in keypackages/<memberId>.bin to request membership. */
    fun prepareJoin(memberId: String): ByteArray

    /** Joins a group from an MLS Welcome relayed via mls/. Returns the state to persist. */
    fun joinGroup(welcome: ByteArray): ByteArray

    /** Public KeyPackage to publish in keypackages/<memberId>.bin (public by design). */
    fun exportKeyPackage(): ByteArray

    /** Emits Welcome + Commit to add a member's KeyPackage (relayed via mls/). */
    fun addMember(keyPackage: ByteArray): AddMemberResult

    /** Applies a relayed MLS message (Commit/Proposal) received from the mls/ folder. */
    fun processRelayedMessage(message: ByteArray)

    /** Removal Commit for a member → new epoch: the excluded member can no longer decrypt anything. */
    fun removeMember(memberId: String): ByteArray

    /** Current memberIds (hex) of the MLS group — used to map an approved join to its memberId. */
    fun memberIds(): List<String>

    /** Encrypts an application message (GeoJSON position, config) in the current epoch. */
    fun encryptApplicationMessage(plaintext: ByteArray): ByteArray

    /** Decrypts a received application message (config.bin, pos/, hist/). */
    fun decryptApplicationMessage(ciphertext: ByteArray): ByteArray

    /** Serialized MLS state (to be stored encrypted via SecureStore). */
    fun exportState(): ByteArray
    fun importState(state: ByteArray)
}

data class CreatedGroup(val state: ByteArray, val keyPackage: ByteArray)

data class AddMemberResult(val welcome: ByteArray, val commit: ByteArray)

class MlsEngineUnavailableException(message: String) : Exception(message)

/** Anchor point of the MLS engine — set by FindMeApp at startup (MlsKmpEngine). */
object MlsEngines {

    @Volatile
    var engine: MlsEngine? = null

    /**
     * Solo-mode MLS engine (single-member group, the account's FindMe/solo/ folder
     * Murena) — independent of the shared-group engine, restored from its own state.
     */
    @Volatile
    var soloEngine: MlsEngine? = null

    fun get(): MlsEngine = engine ?: throw MlsEngineUnavailableException(
        "MLS engine not plugged in (FindMeApp did not initialize it). " +
            "No blob is written in cleartext without an MLS engine."
    )

    fun getSolo(): MlsEngine = soloEngine ?: throw MlsEngineUnavailableException(
        "Solo MLS engine not plugged in (FindMeApp did not initialize it)."
    )
}
