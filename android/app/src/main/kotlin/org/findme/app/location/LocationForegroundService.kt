package org.findme.app.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import org.findme.app.auth.SecureStore
import org.findme.app.mls.MlsEngines
import org.findme.app.sync.GroupSync
import org.findme.app.sync.Heartbeat
import org.findme.app.sync.PositionOutbox
import org.findme.app.sync.SoloSync
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

/**
 * Continuous sharing foreground service (foregroundServiceType="location", persistent notification
 * mandatory). Adaptive loop (ADR 10): each cycle, current position
 * (LocationProvider) → GeoJSON RFC 7946 → MLS encryption → PUT pos/ + hist/, then incoming sync
 * (other members' positions + relayed MLS messages) and cooperative history purge.
 * Interval: 15–30 s in a vehicle, 1–2 min on foot, 5–15 min stopped.
 * No wakelock. In the background, WorkManager takes over (next step).
 */
class LocationForegroundService : Service() {

    companion object {
        private const val TAG = "LocationService"
        private const val CHANNEL_ID = "findme_sharing"
        private const val NOTIF_ID = 1
        const val ACTION_START = "org.findme.app.action.START"
        const val ACTION_STOP = "org.findme.app.action.STOP"

        @Volatile
        var running = false
            private set

        /** Last known positions (encrypted/decrypted GeoJSON), for the map. */
        @Volatile
        var lastPointsJson: String = "[]"

        fun start(context: Context) {
            val i = Intent(context, LocationForegroundService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LocationForegroundService::class.java))
        }
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var detector: MovementDetector? = null
    private var motionWatcher: SignificantMotionWatcher? = null
    private var lastSpeed: Float? = null
    private var loopStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LogFile.init(this)
        LogFile.log(TAG, "onCreate")
        try {
            createNotificationChannel()
            detector = MovementDetector(this)
            detector?.start()
            // Ultra-low-power wake-up on movement start (one-shot hardware trigger, re-armed).
            motionWatcher = SignificantMotionWatcher(this).also { it.start() }
            LogFile.log(TAG, "onCreate OK")
        } catch (e: Exception) {
            LogFile.log(TAG, "onCreate failed: ${e.stackTraceToString()}")
            throw e
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LogFile.log(TAG, "onStartCommand action=${intent?.action}")
        try {
            if (intent?.action == ACTION_STOP) {
                shutdown()
                return START_NOT_STICKY
            }
            startForeground(NOTIF_ID, buildNotification())
            running = true
            if (!loopStarted) {
                loopStarted = true
                scope.launch { loop() }
            }
            LogFile.log(TAG, "onStartCommand OK")
            return START_STICKY
        } catch (e: Exception) {
            LogFile.log(TAG, "onStartCommand failed: ${e.stackTraceToString()}")
            throw e
        }
    }

    private suspend fun loop() {
        LogFile.log(TAG, "loop started")
        val engine = try {
            MlsEngines.get()
        } catch (e: Exception) {
            LogFile.log(TAG, "MLS engine unavailable, stopping: ${e.message}")
            shutdown()
            return
        }
        // The session is re-read EVERY cycle: if the user creates/joins another group
        // while the service is running, we switch groups instead of publishing to the old one.
        // No group session but with a Murena account: solo mode (ADR 15), the personal trace
        // is recorded in the account's FindMe/solo/.
        var currentGroupId: String? = null
        var sync: GroupSync? = null
        var solo: SoloSync? = null
        while (coroutineContext.isActive) {
            val session = SecureStore.loadGroupSession(this)
            val account = SecureStore.loadAccount(this)
            if (session == null && account == null && !SecureStore.loadSharingActive(this)) {
                LogFile.log(TAG, "neither group nor Murena account nor sharing — stopping service")
                shutdown()
                return
            }
            // Heartbeat: when stopped and due, refresh the shared position's datetime
            // WITHOUT taking a GPS fix (the costly part) — just a cheap re-publish.
            val now0 = System.currentTimeMillis()
            if (Heartbeat.isDue(this, now0)) {
                Heartbeat.publish(this)
                val hb = AdaptiveInterval.heartbeatNext(this)
                SecureStore.saveNextHbDueTs(this, now0 + hb)
                SyncScheduler.enqueue(this)
                LogFile.log(TAG, "heartbeat cycle (no GPS fix), next heartbeat in ${hb / 1000} s")
                motionWatcher?.awaitTrigger(hb)
                continue
            }
            val cycleStartTs = System.currentTimeMillis()
            SecureStore.saveLastCycleTs(this, cycleStartTs)
            SyncScheduler.checkRecordingGap(this, cycleStartTs)
            var geojson: String? = null
            var machine = MovementStateMachine()
            try {
                val retention = SecureStore.loadUserRetentionDays(this)
                val loc = LocationProvider.getFreshLocation(this) { provisional ->
                    // Coarse provisional fixes received while waiting for a refined one go to
                    // the RAW trace verbatim (flagged provisional) — only the qualified fix can
                    // reach the filtered trace.
                    try {
                        SecureStore.saveOwnTracePointRaw(
                            this,
                            LocationProvider.stampGeoJson(
                                LocationProvider.buildGeoJson(provisional),
                                SecureStore.loadLastIntervalMs(this),
                                provisional = true,
                                movement = SecureStore.loadMovementClass(this),
                            ),
                            retention,
                        )
                    } catch (e: Exception) {
                        LogFile.log(TAG, "raw provisional point: ${e.message}")
                    }
                }
                lastSpeed = if (loc.hasSpeed()) loc.speed else null
                // Hardware step counter (free non-wakeup read at each cycle): delta since the
                // last cycle, used as walking evidence when no fresh GPS speed exists.
                val stepsDelta = StepCounter.sampleDelta(this)
                // Persist the raw movement inputs so the daemon (app closed) uses the same
                // interval rule as this foreground loop.
                SecureStore.saveMovementState(this, detector?.moving ?: true, lastSpeed)
                // Feed the shared movement state machine (asymmetric hysteresis: fast upgrade,
                // slow downgrade — a traffic jam does not reclassify the device).
                machine = MovementStateMachine(
                    state = MovementState.fromLabel(SecureStore.loadMovementClass(this)),
                    candidate = SecureStore.loadMovementCandidate(this)?.let { MovementState.fromLabel(it) },
                    candidateSinceMs = SecureStore.loadMovementCandidateSince(this),
                )
                val speedAgeMs = if (lastSpeed != null) {
                    System.currentTimeMillis() - SecureStore.loadLastSpeedAtMs(this)
                } else {
                    Long.MAX_VALUE
                }
                val prevState = machine.state
                machine.evaluate(
                    moving = detector?.moving ?: true,
                    speedMps = lastSpeed,
                    speedAgeMs = speedAgeMs,
                    nowMs = System.currentTimeMillis(),
                    vehicleSpeedMps = SecureStore.loadVehicleSpeedMps(this),
                    walkingSpeedMps = SecureStore.loadWalkingSpeedMps(this),
                    speedMaxAgeMs = SecureStore.loadSpeedMaxAgeMs(this),
                    upgradeConfirmMs = SecureStore.loadMovementUpgradeConfirmMs(this),
                    downgradeAfterMs = SecureStore.loadMovementDowngradeAfterMs(this),
                    stepsDelta = stepsDelta,
                )
                SecureStore.saveMovementClass(this, machine.state.label, machine.candidate?.label, machine.candidateSinceMs)
                if (machine.state != prevState) {
                    val detail = "${prevState.label}->${machine.state.label}"
                    LogFile.log(TAG, "movement state change: $detail")
                    SecureStore.logEvent(this, "movement_state", detail)
                    SecureStore.saveOwnTraceEvent(this, "movement_state", detail, retention)
                }
                geojson = LocationProvider.stampGeoJson(LocationProvider.buildGeoJson(loc), SecureStore.loadLastIntervalMs(this), movement = machine.state.label, steps = stepsDelta)
                // Display policy: if the new fix is less accurate than the previous one and the
                // previous point is inside the new accuracy circle, the new point still goes to
                // the history but the previous position stays the displayed current one.
                // (The AGE of the previous point plays no role in this decision.)
                val previous = SecureStore.loadOwnLastPosition(this)
                // If the previous point is kept (reused), it is stamped with the replaced
                // (fresh) fix's datetime so the live display and the trace show it.
                val current = PositionPolicy.displayedCurrent(this, previous, geojson, moving = detector?.moving ?: true)
                // LOCAL STORAGE IS ALWAYS WRITTEN (local-first): works with no account at all;
                // Murena (when present) is only a backup of this local trace.
                SecureStore.saveOwnLastPosition(this, current)
                // RAW trace: every measurement, unfiltered (for investigation) — always the fresh fix.
                SecureStore.saveOwnTracePointRaw(this, geojson, retention)
                // FILTERED trace: only when the point becomes the displayed current position.
                if (current != previous) {
                    SecureStore.saveOwnTracePoint(this, current, retention)
                }
                // Revised ADR 15: EVERY position is first recorded in the account's PRIVATE folder
                // (FindMe/solo/) + the systematic local cache — this is the personal trace,
                // identical in solo mode and in group mode.
                // Shared group folder FIRST: the latest position is pushed there at every
                // cycle (i.e. at the user-defined frequency) so group members see it in
                // near real time. Only the latest position goes to the shared folder.
                if (session != null) {
                    if (sync == null || session.groupId != currentGroupId) {
                        currentGroupId = session.groupId
                        sync = GroupSync.forSession(WebDavClient(), engine, session, account)
                        LogFile.log(TAG, "active session: group ${session.groupId.take(8)}… (${session.role})")
                    }
                    sync!!.publishPosition(this, geojson, currentGeojson = current)
                    val points = sync!!.syncPositions(this)
                    lastPointsJson = points.toString()
                    sync!!.purgeRetention()
                    LogFile.log(TAG, "cycle OK (group ${session.groupId.take(8)}…, ${points.length()} known position(s))")
                }
                // Private folder (FindMe/solo/) + systematic local cache: the personal trace.
                // Local storage is always written (works with no account at all); Murena is
                // the backup when an account exists.
                if (account != null) {
                    if (solo == null) {
                        val base = WebDavClient().findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                        solo = SoloSync.prepare(this, WebDavClient(), account, base, SecureStore.getOrCreateMemberId(this))
                    }
                    // Offline: the queue is flushed to the private folder first.
                    // Flushed raw points go to the history only: the displayed current
                    // position must NOT be overwritten by an unchecked point (PositionPolicy).
                    PositionOutbox.flush(this) { pending ->
                        solo!!.publishPosition(this, pending, currentGeojson = SecureStore.loadOwnLastPosition(this) ?: pending)
                    }
                    solo!!.publishPosition(this, geojson, currentGeojson = current)
                    solo!!.purgeRetention(SecureStore.loadUserRetentionDays(this))
                } else {
                    LogFile.log(TAG, "cycle OK (solo, trace in the private folder)")
                }
            } catch (e: Exception) {
                // Network unavailable: the position goes to the local queue, re-sent later.
                LogFile.log(TAG, "cycle error (position queued): ${e.message}")
                val gj = geojson ?: try {
                    LocationProvider.buildGeoJson(LocationProvider.getFreshLocation(this))
                } catch (e2: Exception) {
                    null
                }
                if (gj != null) {
                    PositionOutbox.enqueue(this, gj)
                } else {
                    LogFile.log(TAG, "cannot queue: no position available")
                }
            }
            // Re-arm the wake-up alarm at every cycle: even if it was lost (Doze, kill),
            // the foreground loop keeps the daemon alive while the app process lives.
            // The alarm interval follows the same movement state as this loop.
            SyncScheduler.enqueue(this)
            val interval = AdaptiveInterval.next(this, machine.state, SecureStore.loadIntervalPresets(this))
            SecureStore.saveLastIntervalMs(this, interval)
            SecureStore.saveNextFixDueTs(this, System.currentTimeMillis() + interval)
            LogFile.log(TAG, "next cycle in ${interval / 1000} s (state=${machine.state.label})")
            // Sleep until the next cycle OR until the significant-motion trigger fires:
            // when movement starts, the next point is taken immediately instead of waiting
            // for the full (possibly "stopped") interval.
            val wokeOnMotion = motionWatcher?.awaitTrigger(interval) == true
            if (wokeOnMotion) {
                SecureStore.logEvent(this, "significant_motion", "state=${machine.state.label}")
                SecureStore.saveOwnTraceEvent(this, "significant_motion", "state=${machine.state.label}", SecureStore.loadUserRetentionDays(this))
                // Debounce: the one-shot sensor can fire repeatedly; a trigger right after a
                // cycle must not start another full GPS+network cycle immediately.
                val minMotion = SecureStore.loadMotionCycleMinIntervalMs(this)
                val elapsed = System.currentTimeMillis() - cycleStartTs
                if (elapsed < minMotion) {
                    motionWatcher?.awaitTrigger(minMotion - elapsed)
                }
            }
        }
    }

    private fun shutdown() {
        running = false
        loopStarted = false
        scope.cancel()
        detector?.stop()
        motionWatcher?.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Location sharing", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        // Android requires a notification while the location foreground service runs, but it
        // is now silent, non-ongoing and minimal: it appears when recording is (re)activated
        // and can be dismissed — it no longer nags persistently.
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FindMe — location recording active")
            .setContentText("Your encrypted (MLS) position is recorded on Murena and/or shared with your group.")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}
