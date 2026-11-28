package org.findme.app

import android.app.Application
import org.findme.app.auth.SecureStore
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.MlsKmpEngine
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile

/**
 * Point d'entrée de l'application FindMe.
 *
 * Principes : aucun service Google (pas de Play Services, pas de FCM), chiffrement de bout en
 * bout (MLS, RFC 9420) — le serveur ne peut lire aucune position — stockage des secrets chiffré
 * via l'Android Keystore (EncryptedSharedPreferences, repris de ShareMyLoc).
 */
class FindMeApp : Application() {

    override fun onCreate() {
        super.onCreate()
        LogFile.init(this)
        // Moteur MLS (mls-kmp, RFC 9420) + restauration de l'état de groupe persisté chiffré.
        // L'état MLS n'est restauré que s'il correspond au groupe de la session enregistrée
        // (sinon le déchiffrement des blobs du groupe actif échouerait).
        var engine = MlsKmpEngine()
        val session = SecureStore.loadGroupSession(this)
        SecureStore.loadMlsState(this)?.let { state ->
            try {
                engine.importState(state)
                if (session != null && engine.groupId != session.groupId) {
                    // État d'un ancien groupe : on ne le garde pas (déchiffrement incohérent).
                    LogFile.log("FindMeApp", "état MLS d'un autre groupe ignoré (${engine.groupId?.take(8)}… != ${session.groupId.take(8)}…)")
                    engine = MlsKmpEngine()
                } else {
                    LogFile.log("FindMeApp", "état MLS restauré (groupe ${engine.groupId?.take(8)}…, epoch ${engine.epoch})")
                }
            } catch (e: Exception) {
                LogFile.log("FindMeApp", "restauration état MLS impossible: ${e.message}")
            }
        }
        MlsEngines.engine = engine
        // Moteur MLS du mode solo (ADR 15) : restauration de l'état persisté, s'il existe.
        val solo = MlsKmpEngine()
        SecureStore.loadSoloMlsState(this)?.let { state ->
            try {
                solo.importState(state)
                LogFile.log("FindMeApp", "état MLS solo restauré (groupe ${solo.groupId?.take(8)}…)")
            } catch (e: Exception) {
                LogFile.log("FindMeApp", "restauration état MLS solo impossible: ${e.message}")
            }
        }
        MlsEngines.soloEngine = solo
        // Alarme de synchro dès le démarrage : indispensable aussi quand aucune session de
        // groupe n'est active (jointure en attente de validation par l'admin).
        SyncScheduler.enqueue(this)
    }
}
