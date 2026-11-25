package org.findme.app

import android.app.Application

/**
 * Point d'entrée de l'application FindMe.
 *
 * Principes : aucun service Google (pas de Play Services, pas de FCM), chiffrement de bout en
 * bout (MLS, RFC 9420) — le serveur ne peut lire aucune position — stockage des secrets chiffré
 * via l'Android Keystore (EncryptedSharedPreferences).
 *
 * TODO(MVP) : initialiser le logger, le stockage sécurisé (SecureStore, repris de ShareMyLoc),
 * le client HTTP (OkHttp), le connecteur UnifiedPush et le WorkManager d'envoi des positions.
 */
class FindMeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // TODO(MVP)
    }
}
