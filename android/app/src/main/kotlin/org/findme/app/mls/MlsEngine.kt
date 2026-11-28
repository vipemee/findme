package org.findme.app.mls

/**
 * Moteur MLS (RFC 9420) — interface unique par laquelle passent tous les blobs écrits sur le
 * backend WebDAV (config.bin, mls/, pos/, hist/) et tous les messages applicatifs
 * (positions GeoJSON, config). Le serveur ne voit que des blobs chiffrés (zero-knowledge).
 *
 * Implémentation : [MlsKmpEngine] (mls-kmp, `com.vitorpamplona.mls:mls`) — RFC 9420 en pur
 * Kotlin, interopérable avec MLS-TS (web V2) et OpenMLS car MLS est standardisé (ADR 6).
 *
 * Tant que [MlsEngines.engine] n'est pas renseigné (au démarrage, FindMeApp le branche),
 *   [MlsEngines.get] lève [MlsEngineUnavailableException] et AUCUN contenu n'est écrit en
 *   clair : la création de groupe échoue proprement avant de toucher au serveur.
 */
interface MlsEngine {

    val groupId: String?
    val epoch: Long

    /** Crée le groupe MLS localement (epoch 0). Renvoie l'état à persister + la KeyPackage. */
    fun createGroup(groupId: String, memberId: String): CreatedGroup

    /** Génère la KeyPackage MLS à publier dans keypackages/<memberId>.bin pour demander l'adhésion. */
    fun prepareJoin(memberId: String): ByteArray

    /** Rejoint un groupe depuis un Welcome MLS relayé via mls/. Renvoie l'état à persister. */
    fun joinGroup(welcome: ByteArray): ByteArray

    /** KeyPackage publique à publier dans keypackages/<memberId>.bin (publique par conception). */
    fun exportKeyPackage(): ByteArray

    /** Émet Welcome + Commit d'ajout pour la KeyPackage d'un membre (relayés via mls/). */
    fun addMember(keyPackage: ByteArray): AddMemberResult

    /** Applique un message MLS relayé (Commit/Proposal) reçu du dossier mls/. */
    fun processRelayedMessage(message: ByteArray)

    /** Commit de retrait d'un membre → nouvelle époque : l'exclu ne peut plus rien déchiffrer. */
    fun removeMember(memberId: String): ByteArray

    /** Chiffre un message applicatif (position GeoJSON, config) dans l'epoch courante. */
    fun encryptApplicationMessage(plaintext: ByteArray): ByteArray

    /** Déchiffre un message applicatif reçu (config.bin, pos/, hist/). */
    fun decryptApplicationMessage(ciphertext: ByteArray): ByteArray

    /** État MLS sérialisé (à stocker chiffré via SecureStore). */
    fun exportState(): ByteArray
    fun importState(state: ByteArray)
}

data class CreatedGroup(val state: ByteArray, val keyPackage: ByteArray)

data class AddMemberResult(val welcome: ByteArray, val commit: ByteArray)

class MlsEngineUnavailableException(message: String) : Exception(message)

/** Point d'ancrage du moteur MLS — renseigné par FindMeApp au démarrage (MlsKmpEngine). */
object MlsEngines {

    @Volatile
    var engine: MlsEngine? = null

    /**
     * Moteur MLS du mode solo (groupe à un seul membre, dossier FindMe/solo/ du compte
     * Murena) — indépendant du moteur de groupe partagé, restauré depuis son propre état.
     */
    @Volatile
    var soloEngine: MlsEngine? = null

    fun get(): MlsEngine = engine ?: throw MlsEngineUnavailableException(
        "Moteur MLS non branché (FindMeApp ne l'a pas initialisé). " +
            "Aucun blob n'est écrit en clair sans moteur MLS."
    )

    fun getSolo(): MlsEngine = soloEngine ?: throw MlsEngineUnavailableException(
        "Moteur MLS solo non branché (FindMeApp ne l'a pas initialisé)."
    )
}
