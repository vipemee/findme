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

/**
 * Periodic background sync (ADR 14 adapted: no push in MVP) via AlarmManager
 * (framework — no androidx.work dependency): setAlarmClock (fires even in Doze),
 * network constraint checked on wake-up. The receiver downloads the modified
 * MLS positions (ETags), applies the messages relayed in mls/, purges the cooperative
 * history, and — when sharing is active — records a fresh position (daemon mode).
 *
 * The wake-up interval is NOT fixed: it is the interval matching the detected movement
 * (vehicle / walking / stopped) from the user settings — the same rule as the foreground
 * loop, whether the app is open or not.
 */
class SyncReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SYNC) return
        LogFile.init(context)
        // goAsync: keeps the process alive until the sync coroutine finishes — otherwise
        // Doze freezes the process right after onReceive and the night cycles never run.
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO + SupervisorJob()).launch {
            // Refresh the movement state first, so the next alarm uses the interval matching
            // the detected movement — the same rule as the foreground loop (app open or closed).
            try {
                val moving = org.findme.app.location.MovementDetector.sampleMotion(appContext)
                SecureStore.saveMovementState(appContext, moving, SecureStore.loadLastSpeedMps(appContext))
            } catch (e: Exception) {
                LogFile.log(TAG, "SyncReceiver movement sample error: ${e.message}")
            }
            val engine = try {
                MlsEngines.get()
            } catch (e: Exception) {
                // MLS engine not plugged in yet: log it and let the next cycle retry.
                LogFile.log(TAG, "SyncReceiver: MLS engine unavailable (${e.message})")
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
                // of the solo trace (the wake-up triggers no GPS read unless sharing is active).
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
                            // Flushed raw points go to the history only — never overwrite the displayed position.
                            PositionOutbox.flush(appContext) { pending ->
                                solo.publishPosition(appContext, pending, currentGeojson = SecureStore.loadOwnLastPosition(appContext) ?: pending)
                            }
                            solo.purgeRetention(SecureStore.loadUserRetentionDays(appContext))
                            // Daemon mode: if sharing is active, the wake-up also
                            // grabs a GPS position and publishes it (the app doesn't need to be open).
                            publishCurrentIfSharing(appContext, solo, null)
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "SyncReceiver solo error: ${e.message}")
                    }
                }
                return@launch
            }
            try {
                val sync = GroupSync.forSession(WebDavClient(), engine, session, SecureStore.loadAccount(appContext))
                // Offline queue: re-send pending positions as soon as the
                // network is back, even if the app is closed.
                // Flushed raw points go to the history only — never overwrite the displayed position.
                PositionOutbox.flush(appContext) { pending ->
                    sync.publishPosition(appContext, pending, currentGeojson = SecureStore.loadOwnLastPosition(appContext) ?: pending)
                }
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
        }.invokeOnCompletion {
            // setAlarmClock is a one-shot alarm: reschedule the next wake-up AFTER the work
            // (so it uses the refreshed movement state), then release the goAsync() process.
            SyncScheduler.enqueue(appContext)
            pendingResult.finish()
        }
    }

    /**
     * Daemon mode: if location sharing is active, grabs a fresh position and
     * publishes it in the account's private folder ([solo], always) and in the shared folder of the
     * group ([group], latest position only). Called on each alarm wake-up:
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
            val retention = SecureStore.loadUserRetentionDays(context)
            val loc = org.findme.app.location.LocationProvider.getFreshLocation(context) { provisional ->
                // Coarse provisional fixes go to the RAW trace verbatim (never the filtered one).
                try {
                    SecureStore.saveOwnTracePointRaw(
                        context,
                        org.findme.app.location.LocationProvider.buildGeoJson(provisional),
                        retention,
                    )
                } catch (e: Exception) {
                    LogFile.log(TAG, "daemon raw provisional point: ${e.message}")
                }
            }
            if (loc.hasSpeed()) {
                SecureStore.saveMovementState(context, SecureStore.loadLastMoving(context), loc.speed)
            }
            val geojson = org.findme.app.location.LocationProvider.buildGeoJson(loc)
            // RAW trace always gets the fresh fix.
            SecureStore.saveOwnTracePointRaw(context, geojson, retention)
            // Same display policy as the foreground service: the displayed current position is
            // the fresh fix only if it passes PositionPolicy, else the previous point is kept
            // (re-stamped with the replaced fix's datetime).
            val previous = SecureStore.loadOwnLastPosition(context)
            val current = org.findme.app.location.PositionPolicy.displayedCurrent(
                context, previous, geojson, moving = SecureStore.loadLastMoving(context),
            )
            SecureStore.saveOwnLastPosition(context, current)
            if (current != previous) {
                SecureStore.saveOwnTracePoint(context, current, retention)
            }
            try {
                solo?.publishPosition(context, geojson, currentGeojson = current)
            } catch (e: Exception) {
                PositionOutbox.enqueue(context, geojson)
                LogFile.log(TAG, "daemon solo queued: ${e.message}")
            }
            try {
                group?.publishPosition(context, geojson, currentGeojson = current)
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
        // No fixed interval: the daemon uses the interval matching the detected movement
        // (vehicle / walking / stopped) from the user settings — the same rule as the
        // foreground loop, whether the app is open or not.
        val interval = org.findme.app.location.AdaptiveInterval.next(
            context,
            moving = SecureStore.loadLastMoving(context),
            lastSpeedMps = SecureStore.loadLastSpeedMps(context),
            ranges = SecureStore.loadIntervalPresets(context),
        )
        val firstTrigger = System.currentTimeMillis() + interval
        // setAlarmClock: fires even in Doze (unlike setAndAllowWhileIdle, which deep-Doze can
        // defer by tens of minutes — that caused long recording gaps). One-shot: rescheduled
        // by the receiver and by every foreground-service cycle.
        alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(firstTrigger, pending), pending)
        LogFile.log("SyncScheduler", "sync alarm scheduled (${interval / 1000} s, setAlarmClock)")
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
