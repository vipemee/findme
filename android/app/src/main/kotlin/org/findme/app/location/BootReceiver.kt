package org.findme.app.location

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import org.findme.app.auth.SecureStore
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile

/**
 * Au démarrage de l'appareil : reprogramme la synchro périodique WorkManager.
 *
 * Le service foreground de partage n'est PAS redémarré ici : depuis Android 12, un service
 * foreground ne peut pas être lancé depuis l'arrière-plan (BOOT_COMPLETED n'est pas une
 * exemption). Il est redémarré par HomeActivity à la prochaine ouverture de l'app si le
 * partage était actif (SecureStore.loadSharingActive).
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        LogFile.init(context)
        LogFile.log(TAG, "BOOT_COMPLETED : reprogrammation de l'alarme de synchro")
        SyncScheduler.enqueue(context)
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
