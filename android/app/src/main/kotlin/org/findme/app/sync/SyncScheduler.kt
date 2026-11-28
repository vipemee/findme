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
import org.findme.app.mls.GroupRepository
import org.findme.app.mls.InviteLink
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.MlsKmpEngine
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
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
            val engine = try {
                MlsEngines.get()
            } catch (e: Exception) {
                // Moteur MLS pas encore branché : on logue et on laisse le prochain cycle retenter.
                LogFile.log(TAG, "SyncReceiver: moteur MLS indisponible (${e.message})")
                SyncScheduler.enqueue(appContext)
                return@launch
            }
            val session = SecureStore.loadGroupSession(appContext)
            if (session == null) {
                // Pas encore membre du groupe : une demande d'adhésion peut avoir été validée
                // par l'admin entre-temps — on tente de traiter le Welcome relayé dans mls/.
                try {
                    val pending = SecureStore.loadPendingJoin(appContext)
                    val invite = pending?.let { InviteLink.parse(it.inviteLink) }
                    if (pending != null && invite != null) {
                        (engine as? MlsKmpEngine)?.importPendingBundle(pending.bundle)
                        val joined = GroupRepository(WebDavClient(), engine)
                            .tryCompletePendingJoin(invite, SecureStore.getOrCreateMemberId(appContext))
                        if (joined != null) {
                            SecureStore.saveGroupSession(appContext, joined)
                            SecureStore.saveMlsState(appContext, engine.exportState())
                            SecureStore.clearPendingJoin(appContext)
                            LogFile.log(TAG, "adhésion validée en arrière-plan, groupe ${joined.groupId} rejoint")
                        }
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "SyncReceiver jointure en attente erreur: ${e.message}")
                }
                // Toujours pas de groupe : si un compte Murena est configuré, on fait la purge
                // coopérative de la trace solo (le réveil 15 min ne déclenche aucune lecture GPS).
                if (SecureStore.loadGroupSession(appContext) == null) {
                    try {
                        val account = SecureStore.loadAccount(appContext)
                        if (account != null) {
                            val base = WebDavClient().findAccountBase(
                                account.server,
                                DavCredentials.Account(account.loginName, account.appPassword),
                            )
                            val solo = SoloSync.prepare(
                                appContext, WebDavClient(), account, base,
                                SecureStore.getOrCreateMemberId(appContext),
                            )
                            PositionOutbox.flush(appContext) { pending -> solo.publishPosition(appContext, pending) }
                            solo.purgeRetention(SecureStore.loadUserRetentionDays(appContext))
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "SyncReceiver solo erreur: ${e.message}")
                    }
                }
                SyncScheduler.enqueue(appContext)
                return@launch
            }
            try {
                val sync = GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(appContext))
                // File d'attente hors-ligne : réexpédie les positions en attente dès que le
                // réseau est de retour, même si l'app est fermée.
                PositionOutbox.flush(appContext) { pending -> sync.publishPosition(appContext, pending) }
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
