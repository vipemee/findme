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
 * Periodic background sync (ADR 14 adapted: no push in MVP) via AlarmManager
 * (framework — no androidx.work dependency): setAndAllowWhileIdle, 15 min period
 * (Doze ceiling), network constraint checked on wake-up. The receiver downloads the modified
 * MLS positions (ETags), applies the messages relayed in mls/ and purges the cooperative history.
 * It does NOT send the position (the foreground service handles that): a 15-min wake-up triggers
 * no GPS read.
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
                // MLS engine not plugged in yet: log it and let the next cycle retry.
                LogFile.log(TAG, "SyncReceiver: MLS engine unavailable (${e.message})")
                SyncScheduler.enqueue(appContext)
                return@launch
            }
            val session = SecureStore.loadGroupSession(appContext)
            if (session == null) {
                // Not a group member yet: a join request may have been approved
                // by the admin in the meantime — try to process the Welcome relayed in mls/.
                try {
                    val pending = SecureStore.loadPendingJoin(appContext)
                    val invite = pending?.let { InviteLink.parse(it.inviteLink) }
                    if (pending != null && invite != null) {
                        val accountCreds = SecureStore.loadAccount(appContext)
                        if (accountCreds != null) {
                            (engine as? MlsKmpEngine)?.importPendingBundle(pending.bundle)
                            val dav = WebDavClient()
                            val account = DavCredentials.Account(accountCreds.loginName, accountCreds.appPassword)
                            val base = dav.findAccountBase(accountCreds.server, account)
                            val joined = GroupRepository(dav, engine)
                                .tryCompletePendingJoin(
                                    invite,
                                    SecureStore.getOrCreateMemberId(appContext),
                                    accountCreds.loginName,
                                    account,
                                    accountCreds.server,
                                    base,
                                )
                            if (joined != null) {
                                SecureStore.saveGroupSession(appContext, joined)
                                SecureStore.saveMlsState(appContext, engine.exportState())
                                SecureStore.clearPendingJoin(appContext)
                                LogFile.log(TAG, "join approved in the background, group ${joined.groupId} joined")
                            }
                        }
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "SyncReceiver pending join error: ${e.message}")
                }
                // Still no group: if a Murena account is configured, do the cooperative purge
                // of the solo trace (the 15-min wake-up triggers no GPS read).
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
                            // Daemon mode: if sharing is active, the 15-min wake-up also
                            // grabs a GPS position and publishes it (the app doesn't need to be open).
                            publishCurrentIfSharing(appContext, solo, null)
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "SyncReceiver solo error: ${e.message}")
                    }
                }
                SyncScheduler.enqueue(appContext)
                return@launch
            }
            try {
                val sync = GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(appContext))
                // Offline queue: re-send pending positions as soon as the
                // network is back, even if the app is closed.
                PositionOutbox.flush(appContext) { pending -> sync.publishPosition(appContext, pending) }
                // Daemon mode: same, the current position is published even with the app closed.
                val account = SecureStore.loadAccount(appContext)
                if (account != null) {
                    try {
                        val base = WebDavClient().findAccountBase(
                            account.server,
                            DavCredentials.Account(account.loginName, account.appPassword),
                        )
                        val solo = SoloSync.prepare(appContext, WebDavClient(), account, base, SecureStore.getOrCreateMemberId(appContext))
                        publishCurrentIfSharing(appContext, solo, sync)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "SyncReceiver daemon solo error: ${e.message}")
                    }
                } else {
                    publishCurrentIfSharing(appContext, null, sync)
                }
                val points = sync.syncPositions(appContext)
                sync.purgeRetention()
                LogFile.log(TAG, "SyncReceiver OK (${points.length()} position(s))")
            } catch (e: Exception) {
                LogFile.log(TAG, "SyncReceiver error: ${e.message}")
            }
        }
        // setAndAllowWhileIdle is a one-shot alarm: reschedule the next wake-up.
        SyncScheduler.enqueue(context.applicationContext)
    }

    /**
     * Daemon mode: if location sharing is active, grabs a fresh position and
     * publishes it in the account's private folder ([solo], always) and in the shared folder of the
     * group ([group], latest position only). Called on the 15-min alarm wake-up:
     * the app keeps recording even when closed (the foreground service remains the main
     * mechanism while the app is open).
     */
    private fun publishCurrentIfSharing(
        context: android.content.Context,
        solo: SoloSync?,
        group: GroupSync?,
    ) {
        if (!SecureStore.loadSharingActive(context)) return
        try {
            val loc = org.findme.app.location.LocationProvider.getFreshLocation(context, timeoutS = 10)
            val geojson = org.findme.app.location.LocationProvider.buildGeoJson(loc)
            try {
                solo?.publishPosition(context, geojson)
            } catch (e: Exception) {
                PositionOutbox.enqueue(context, geojson)
                LogFile.log(TAG, "daemon solo queued: ${e.message}")
            }
            try {
                group?.publishPosition(context, geojson)
            } catch (e: Exception) {
                LogFile.log(TAG, "daemon group failed: ${e.message}")
            }
            LogFile.log(TAG, "daemon: position published (app closed)")
        } catch (e: Exception) {
            LogFile.log(TAG, "daemon: no position available: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SyncReceiver"
        const val ACTION_SYNC = "org.findme.app.action.SYNC"
    }
}

/** Schedules (or reschedules) the periodic sync alarm, Doze-tolerant. */
object SyncScheduler {

    private const val REQUEST_CODE = 4242

    /** Sharing active: wake every 5 min max (the daemon publishes a position each time). */
    private const val INTERVAL_SHARING_MS = 5 * 60_000L

    fun enqueue(context: Context) {
        // Sharing off: no background wakeup at all — the user opens the app to see positions,
        // and recording/sync only happens while the app runs.
        if (!SecureStore.loadSharingActive(context)) {
            cancel(context)
            return
        }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, SyncReceiver::class.java).setAction(SyncReceiver.ACTION_SYNC)
        val pending = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0),
        )
        val interval = INTERVAL_SHARING_MS
        val firstTrigger = System.currentTimeMillis() + interval
        // setAlarmClock: fires even in Doze (unlike setAndAllowWhileIdle, which deep-Doze can
        // defer by tens of minutes — that caused long recording gaps). One-shot: rescheduled
        // by the receiver and by every foreground-service cycle.
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(firstTrigger, pending), pending)
        LogFile.log("SyncScheduler", "sync alarm scheduled (${interval / 60_000} min, setAlarmClock)")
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
