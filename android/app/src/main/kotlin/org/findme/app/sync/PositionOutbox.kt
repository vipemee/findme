package org.findme.app.sync

import android.content.Context
import org.findme.app.auth.SecureStore
import org.findme.app.util.LogFile
import org.json.JSONArray

/**
 * File d'attente hors-ligne des positions (ADR 15) : si le backend WebDAV (Murena) est
 * temporairement indisponible (réseau coupé, serveur down), la position courante est stockée
 * localement en clair dans SecureStore et réexpédiée dans l'ordre chronologique dès que le
 * réseau revient — au prochain cycle du service foreground ou au réveil de l'alarme 15 min.
 *
 * Aucun chiffrement MLS ici : le cache local est dans l'EncryptedSharedPreferences (Keystore),
 * et les points repartent chiffrés via le publish habituel.
 */
object PositionOutbox {

    private const val TAG = "PositionOutbox"

    /**
     * Tente d'envoyer les positions en attente, de la plus ancienne à la plus récente.
     * S'arrête à la première erreur réseau (les restantes restent en file).
     * Renvoie le nombre de positions envoyées.
     */
    fun flush(context: Context, publish: (geojson: String) -> Unit): Int {
        var sent = 0
        while (true) {
            val pending = SecureStore.loadPendingPositions(context)
            if (pending.length() == 0) break
            val first = pending.optString(0, "")
            if (first.isEmpty()) break
            try {
                publish(first)
                // Envoi OK : on retire le point de la file.
                val rest = JSONArray()
                for (i in 1 until pending.length()) rest.put(pending.get(i))
                SecureStore.savePendingPositions(context, rest)
                sent++
            } catch (e: Exception) {
                LogFile.log(TAG, "flush arrêté (réseau toujours indisponible ?): ${e.message}")
                break
            }
        }
        if (sent > 0) LogFile.log(TAG, "$sent position(s) en attente réexpédiée(s)")
        return sent
    }

    /** Nombre de positions en attente d'envoi. */
    fun pendingCount(context: Context): Int = SecureStore.loadPendingPositions(context).length()

    /** Ajoute une position à la file (réseau indisponible). */
    fun enqueue(context: Context, geojson: String) {
        SecureStore.enqueuePendingPosition(context, geojson)
        LogFile.log(TAG, "position mise en file d'attente (total: ${pendingCount(context)})")
    }
}
