package io.github.vipemee.hopmap.mls

/**
 * MLS engine (RFC 9420) — single interface through which all blobs written to the
 * WebDAV backend (config.bin, mls/, pos/, hist/) and all application messages
 * (GeoJSON positions, config) pass. The server only sees encrypted blobs (zero-knowledge).
 *
 * Implementation: [MlsKmpEngine] (mls-kmp, `com.vitorpamplona.mls:mls`) — pure-Kotlin RFC 9420,
 * interoperable with MLS-TS (web V2) and OpenMLS because MLS is standardized (ADR 6).
 *
 * As long as [MlsEngines.engine] is not set (at startup, HopMapApp plugs it in),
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

    /**
     * Joins a group from an MLS Welcome relayed via mls/. Returns the state to persist.
     * [expectedGroupId] (from the invitation): a Welcome for any other group is refused
     * BEFORE it replaces the current state (A1-5).
     */
    fun joinGroup(welcome: ByteArray, expectedGroupId: String? = null): ByteArray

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

    /** memberId (hex) -> that member's MLS signature public key, for safety numbers (A1-8). */
    fun memberSignatureKeys(): Map<String, ByteArray> = emptyMap()

    /** RFC 9420 epoch authenticator of the current epoch (same for every member), or null. */
    fun epochAuthenticator(): ByteArray? = null

    /** Encrypts an application message (GeoJSON position, config) in the current epoch. */
    fun encryptApplicationMessage(plaintext: ByteArray): ByteArray

    /** Decrypts a received application message (config.bin, pos/, hist/). */
    fun decryptApplicationMessage(ciphertext: ByteArray): ByteArray = decryptWithSender(ciphertext).content

    /**
     * Decrypts and reports WHO sent it: the MLS-authenticated sender's memberId (hex), or null
     * when it cannot be resolved. Callers that attribute data to a member MUST check it (A1-3):
     * any member can write any file in the shared folder, only the MLS signature says who wrote it.
     */
    fun decryptWithSender(ciphertext: ByteArray): Decrypted

    /** Serialized MLS state (to be stored encrypted via SecureStore). */
    fun exportState(): ByteArray
    fun importState(state: ByteArray)
}

data class CreatedGroup(val state: ByteArray, val keyPackage: ByteArray)

data class AddMemberResult(val welcome: ByteArray, val commit: ByteArray)

/** A decrypted application message and its MLS-authenticated sender (memberId hex, null if unknown). */
class Decrypted(val content: ByteArray, val senderId: String?)

class MlsEngineUnavailableException(message: String) : Exception(message)

/** Anchor point of the MLS engine — set by HopMapApp at startup (MlsKmpEngine). */
object MlsEngines {

    @Volatile
    var engine: MlsEngine? = null

    /**
     * Solo-mode MLS engine (single-member group, the account's HopMap/solo/ folder
     * Murena) — independent of the shared-group engine, restored from its own state.
     */
    @Volatile
    var soloEngine: MlsEngine? = null

    /**
     * Group engine whose state is persisted after every state change (A0-3), under ITS OWN
     * group id (A0-5): several groups never overwrite each other's state.
     */
    fun newGroupEngine(context: android.content.Context): MlsKmpEngine {
        val app = context.applicationContext
        lateinit var e: MlsKmpEngine
        e = MlsKmpEngine(persister = { bytes ->
            e.groupId?.let { io.github.vipemee.hopmap.auth.SecureStore.saveMlsStateFor(app, it, bytes) }
        })
        return e
    }

    /** A0-5: one engine per group id, restored lazily from that group's own state. */
    private val byGroup = java.util.concurrent.ConcurrentHashMap<String, MlsKmpEngine>()

    @Volatile
    private var appContext: android.content.Context? = null

    /** Called once by HopMapApp when the engines are ready. */
    fun init(context: android.content.Context, blank: MlsEngine) {
        appContext = context.applicationContext
        engine = blank
    }

    /** The engine of [groupId] (restored from its saved state the first time). */
    @Synchronized
    fun forGroup(groupId: String): MlsEngine {
        val key = groupId.lowercase()
        byGroup[key]?.let { return it }
        val ctx = appContext ?: return get()
        val e = newGroupEngine(ctx)
        io.github.vipemee.hopmap.auth.SecureStore.loadMlsStateFor(ctx, key)?.let { state ->
            try {
                e.importState(state)
            } catch (ex: Exception) {
                io.github.vipemee.hopmap.util.LogFile.log("MlsEngines", "MLS state of group ${key.take(8)} unreadable: ${ex.message}")
            }
        }
        byGroup[key] = e
        return e
    }

    /** A fresh engine for creating or joining a group: never the active group's engine (A0-5). */
    fun fresh(): MlsKmpEngine = newGroupEngine(appContext ?: throw MlsEngineUnavailableException("MLS engines not initialised yet"))

    /** Registers [e] under its group id once it holds a group (after create/join). */
    fun register(e: MlsEngine) {
        val gid = e.groupId ?: return
        if (e is MlsKmpEngine) byGroup[gid.lowercase()] = e
    }

    /** Forgets a group the user left or deleted: engine and saved state. */
    fun forget(context: android.content.Context, groupId: String) {
        byGroup.remove(groupId.lowercase())
        io.github.vipemee.hopmap.auth.SecureStore.removeMlsStateFor(context, groupId)
    }

    /** Solo engine whose state is persisted after every state change (A0-3). */
    fun newSoloEngine(context: android.content.Context): MlsKmpEngine {
        val app = context.applicationContext
        return MlsKmpEngine(persister = { io.github.vipemee.hopmap.auth.SecureStore.saveSoloMlsState(app, it) })
    }

    /** Serialises the one-time solo engine initialisation (HopMapApp vs SoloSync.prepare race, A0-4). */
    val soloInitLock = Any()

    /**
     * The engine of the ACTIVE group session (A0-5), or the blank engine when there is no
     * group. Throws while HopMapApp has not initialised the engines.
     */
    fun get(): MlsEngine {
        val blank = engine ?: throw MlsEngineUnavailableException(
            "MLS engine not plugged in (HopMapApp did not initialize it). " +
                "No blob is written in cleartext without an MLS engine."
        )
        val ctx = appContext ?: return blank
        val gid = io.github.vipemee.hopmap.auth.SecureStore.loadGroupSession(ctx)?.groupId ?: return blank
        return forGroup(gid)
    }

    /**
     * Waits (suspending) for HopMapApp's background init to plug in the engine — a cold
     * process start (alarm wake, sticky service restart) can reach this before the init
     * thread has restored the MLS state. Throws [MlsEngineUnavailableException] after [timeoutMs].
     */
    suspend fun await(timeoutMs: Long): MlsEngine {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (engine != null) return get() // A0-5: the ACTIVE group's engine
            if (System.currentTimeMillis() >= deadline) return get()
            kotlinx.coroutines.delay(100)
        }
    }

    fun getSolo(): MlsEngine = soloEngine ?: throw MlsEngineUnavailableException(
        "Solo MLS engine not plugged in (HopMapApp did not initialize it)."
    )
}
