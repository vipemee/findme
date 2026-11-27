package org.findme.app.sync

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.findme.app.auth.SecureStore
import org.findme.app.mls.MlsEngines
import org.findme.app.util.LogFile
import org.findme.app.webdav.WebDavClient
import java.util.concurrent.TimeUnit

/**
 * Synchro périodique en arrière-plan (ADR 14 adapté : pas de push en MVP) via AlarmManager
 * (framework — aucune dépendance androidx.work) : setAndAllowWhileIdle, période 15 min
 * (plafond de Doze), contrainte réseau vérifiée au réveil. Le récepteur télécharge les positions
 * MLS modifiées (ETags), applique les messages relayés dans mls/ et purge l'historique coopératif.
 * Il n'envoie PAS la position (le service foreground s'en charge) : un réveil 15 min ne
 * déclenche aucune lecture GPS.
 */
class SyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SYNC) return
        LogFile.init(context)
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            val appContext = context.applicationContext
            val session = SecureStore.loadGroupSession(appContext) ?: return@launch
            val engine = try {
                MlsEngines.get()
            } catch (e: Exception) {
                // Moteur MLS pas encore branché : on logue et on laisse le prochain cycle retenter.
                LogFile.log(TAG, "SyncReceiver: moteur MLS indisponible (${e.message})")
                return@launch
            }
            try {
                val sync = GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(appContext))
                val points = sync.syncPositions(appContext)
                sync.purgeRetention()
                LogFile.log(TAG, "SyncReceiver OK (${points.length()} position(s))")
            } catch (e: Exception) {
                LogFile.log(TAG, "SyncReceiver erreur: ${e.message}")
            }
        }
        // setAndAllowWhileIdle est une alarme one-shot : on reprogramme le prochain réveil.
        SyncScheduler.enqueue(context.applicationContext)
    }

    companion object {
        private const val TAG = "SyncReceiver"
        const val ACTION_SYNC = "org.findme.app.action.SYNC"
    }
}

/** Programme (ou reprogramme) l'alarme périodique de synchro : 15 min, tolérante au Doze. */
object SyncScheduler {

    private const val REQUEST_CODE = 4242

    fun enqueue(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, SyncReceiver::class.java).setAction(SyncReceiver.ACTION_SYNC)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0),
        )
        val interval = TimeUnit.MINUTES.toMillis(15)
        val firstTrigger = System.currentTimeMillis() + interval
        alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, firstTrigger, pending)
        // setAndAllowWhileIdle n'est pas une alarme répétitive : on reschedule dans le receiver.
        LogFile.log("SyncScheduler", "alarme de synchro programmée (15 min, setAndAllowWhileIdle)")
    }

    fun cancel(context: Context) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, SyncReceiver::class.java).setAction(SyncReceiver.ACTION_SYNC)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_NO_CREATE or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0),
        )
        if (pending != null) {
            alarmManager.cancel(pending)
            pending.cancel()
        }
    }
}
