package io.github.vipemee.hopmap.location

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
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.sync.GroupSync
import io.github.vipemee.hopmap.sync.Heartbeat
import io.github.vipemee.hopmap.sync.PositionOutbox
import io.github.vipemee.hopmap.sync.SoloSync
import io.github.vipemee.hopmap.sync.SyncScheduler
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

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
        private const val CHANNEL_ID = "hopmap_sharing"
        private const val NOTIF_ID = 1
        const val ACTION_START = "io.github.vipemee.hopmap.action.START"
        const val ACTION_STOP = "io.github.vipemee.hopmap.action.STOP"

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
    @Volatile private var detector: MovementDetector? = null
    @Volatile private var motionWatcher: SignificantMotionWatcher? = null
    private var sensorThread: android.os.HandlerThread? = null
    private var lastSpeed: Float? = null
    private var loopStarted = false
    private var gaspReceiver: io.github.vipemee.hopmap.sync.GaspReceiver? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LogFile.init(this)
        LogFile.log(TAG, "onCreate")
        // Nothing else here: startForeground must come first (onStartCommand), and the sensor
        // setup reads SecureStore (disk/Keystore I/O) — it is done on IO in the loop.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        // startForeground FIRST, before any other work (the 5 s startForegroundService deadline).
        // It can throw (Android 12+ ForegroundServiceStartNotAllowedException from the background,
        // Android 14 SecurityException without the location permission): never crash the app
        // for it — log, stop, and let the alarm daemon keep recording.
        try {
            createNotificationChannel()
            androidx.core.app.ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                } else {
                    0
                },
            )
        } catch (e: Exception) {
            LogFile.log(TAG, "startForeground refused, service not started: ${e.javaClass.simpleName}: ${e.message}")
            shutdown()
            return START_NOT_STICKY
        }
        LogFile.log(TAG, "onStartCommand action=${intent?.action}")
        running = true
        if (!loopStarted) {
            loopStarted = true
            scope.launch { loop() }
        }
        return START_STICKY
    }

    /** Sensors on a dedicated HandlerThread (never the main looper), set up from IO. */
    private fun startSensors() {
        try {
            val t = android.os.HandlerThread("fgs-sensors").apply { start() }
            sensorThread = t
            detector = MovementDetector(this).also { it.start(android.os.Handler(t.looper)) }
            // Ultra-low-power wake-up on movement start (one-shot hardware trigger, re-armed).
            motionWatcher = SignificantMotionWatcher(this).also { it.start() }
            // F10-3: last-gasp broadcasts (low battery, shutdown, location switch) while recording.
            if (gaspReceiver == null) {
                val r = io.github.vipemee.hopmap.sync.GaspReceiver()
                androidx.core.content.ContextCompat.registerReceiver(this, r, io.github.vipemee.hopmap.sync.GaspReceiver.filter(), androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                gaspReceiver = r
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "sensor setup failed: ${e.message}")
        }
    }

    private suspend fun loop() {
        LogFile.log(TAG, "loop started")
        startSensors()
        val engine = try {
            // Cold sticky restart: HopMapApp restores the MLS state on a background thread —
            // wait for it instead of stopping the service for good.
            MlsEngines.await(SecureStore.loadEngineInitTimeoutMs(this))
        } catch (e: Exception) {
            LogFile.log(TAG, "MLS engine unavailable, stopping: ${e.message}")
            shutdown()
            return
        }
        // The session is re-read EVERY cycle: if the user creates/joins another group
        // while the service is running, we switch groups instead of publishing to the old one.
        // No group session but with a Murena account: solo mode (ADR 15), the personal trace
        // is recorded in the account's HopMap/solo/.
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
            // F5-2: the gap check compares with the PREVIOUS cycle, so it runs before the time is overwritten.
            SyncScheduler.checkRecordingGap(this, cycleStartTs)
            SecureStore.saveLastCycleTs(this, cycleStartTs)
            var geojson: String? = null
            var accepted = false
            var thinnedUpload: List<String>? = null // F4-3: points to queue instead of the fresh fix (vehicle state)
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
                    lastVehicleSpeedAtMs = SecureStore.loadLastVehicleSpeedAtMs(this),
                )
                // Age of the speed = age of the fix that carries it (the stored "last speed at"
                // was just rewritten by saveMovementState above, so it was always ~0).
                val speedAgeMs = if (lastSpeed != null) {
                    (System.currentTimeMillis() - loc.time).coerceAtLeast(0L)
                } else {
                    Long.MAX_VALUE
                }
                // F11: speed between successive good fixes + average speed over a gap.
                val evidence = MovementEvidence.observe(this, LocationProvider.buildGeoJson(loc))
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
                    vehicleHoldMs = SecureStore.loadVehicleHoldMs(this),
                    impliedSpeedMps = evidence.speedMps,
                    impliedPairs = evidence.pairs,
                    gapSpeedMps = evidence.gapSpeedMps,
                    impliedMinPairs = SecureStore.loadImpliedMinPairs(this),
                )
                SecureStore.saveMovementClass(this, machine.state.label, machine.candidate?.label, machine.candidateSinceMs)
                SecureStore.saveLastVehicleSpeedAtMs(this, machine.lastVehicleSpeedAtMs)
                // A2-3: continuous GNSS while in a vehicle (setting), off otherwise.
                // F3-2: duty-cycled (relaxed when speed and heading are steady, closed after a still minute).
                if (machine.state == MovementState.VEHICLE && SecureStore.loadVehicleContinuousGps(this)) {
                    ContinuousGnss.noteCycleFix(lastSpeed)
                    ContinuousGnss.ensure(
                        this, SecureStore.loadVehicleGpsIntervalMs(this), SecureStore.loadVehicleGpsMinDistanceM(this),
                        SecureStore.loadGnssDutyParams(this),
                    )
                } else {
                    ContinuousGnss.stop(this)
                }
                // Fixes the continuous request got since the last cycle: into the trace, so the
                // drive is dense (raw always; filtered when accurate enough).
                for (f in ContinuousGnss.drainBefore(loc.time)) {
                    val g = LocationProvider.stampGeoJson(LocationProvider.buildGeoJson(f), SecureStore.loadLastIntervalMs(this), movement = MovementState.VEHICLE.label)
                    // F2: same acceptance rule as every other point (raw keeps it either way).
                    val v = PositionGate.check(this, g, MovementState.VEHICLE.label)
                    SecureStore.saveOwnTracePointRaw(this, PositionGate.markRaw(g, v), retention)
                    if (v.accepted && f.accuracy < SecureStore.loadGoodAccuracyM(this)) {
                        // F4-3: thinned in vehicle state; only final points reach the trace and the upload queue.
                        for (t in io.github.vipemee.hopmap.trace.TraceRecorder.offer(this, g, vehicle = true)) {
                            SecureStore.saveOwnTracePoint(this, t, retention)
                            if (io.github.vipemee.hopmap.sync.UploadPacer.enabled(this)) io.github.vipemee.hopmap.sync.UploadPacer.defer(this, t)
                        }
                    }
                }
                if (machine.state != prevState) {
                    val detail = "${prevState.label}->${machine.state.label}"
                    LogFile.log(TAG, "movement state change: $detail")
                    SecureStore.logEvent(this, "movement_state", detail)
                    SecureStore.saveOwnTraceEvent(this, "movement_state", detail, retention)
                }
                geojson = LocationProvider.stampGeoJson(LocationProvider.buildGeoJson(loc), SecureStore.loadLastIntervalMs(this), movement = machine.state.label, steps = stepsDelta, gapMovement = MovementEvidence.gapClass(this, evidence), gapReason = SecureStore.takeGapReason(this))
                // Display policy: if the new fix is less accurate than the previous one and the
                // previous point is inside the new accuracy circle, the new point still goes to
                // the history but the previous position stays the displayed current one.
                // (The AGE of the previous point plays no role in this decision.)
                val previous = SecureStore.loadOwnLastPosition(this)
                // If the previous point is kept (reused), it is stamped with the replaced
                // (fresh) fix's datetime so the live display and the trace show it.
                // F2 + F8: the shared acceptance rule first. A rejected fix (coarse, non-GPS while
                // moving or just after GPS, stale repeat, duplicate, impossible jump) stays in the
                // RAW trace only: no displayed position, no filtered point, no upload, no queue.
                val verdict = PositionGate.check(this, geojson)
                accepted = verdict.accepted
                val current = if (verdict == io.github.vipemee.hopmap.location.PositionAcceptance.Verdict.ACCEPT) {
                    PositionPolicy.displayedCurrent(this, previous, geojson, moving = detector?.moving ?: true)
                } else {
                    previous ?: geojson
                }
                // RAW trace: every measurement, unfiltered (for investigation) — always the fresh fix.
                SecureStore.saveOwnTracePointRaw(this, PositionGate.markRaw(geojson, verdict), retention)
                if (verdict == io.github.vipemee.hopmap.location.PositionAcceptance.Verdict.ACCEPT) {
                    // LOCAL STORAGE IS ALWAYS WRITTEN (local-first): works with no account at all;
                    // Murena (when present) is only a backup of this local trace.
                    SecureStore.saveOwnLastPosition(this, current)
                    // FILTERED trace: only when the point becomes the displayed current position.
                    val vehicleNow = machine.state == MovementState.VEHICLE
                    if (io.github.vipemee.hopmap.trace.TraceRecorder.thinningActive(this, vehicleNow)) thinnedUpload = emptyList()
                    if (current != previous) {
                        // F4-3: thinned in vehicle state (the current position above stays current).
                        val finals = io.github.vipemee.hopmap.trace.TraceRecorder.offer(this, current, vehicleNow)
                        for (t in finals) SecureStore.saveOwnTracePoint(this, t, retention)
                        if (thinnedUpload != null) thinnedUpload = finals
                    }
                } else if (verdict.accepted) {
                    SecureStore.saveOwnTracePoint(this, geojson, retention) // older GPS fix: trace only, sorted by time on load
                }
                // Revised ADR 15: EVERY position is first recorded in the account's PRIVATE folder
                // (HopMap/solo/) + the systematic local cache — this is the personal trace,
                // identical in solo mode and in group mode.
                // Shared group folder FIRST: the latest position is pushed there at every
                // cycle (i.e. at the user-defined frequency) so group members see it in
                // near real time. Only the latest position goes to the shared folder.
                if (!accepted) {
                    LogFile.log(TAG, "cycle OK (fix not accepted: kept in the raw trace only, nothing recorded or uploaded)")
                } else if (io.github.vipemee.hopmap.sync.UploadPacer.enabled(this)) {
                    // A1-12 fixed schedule: no network in the movement-paced cycle; the point
                    // waits for the next upload slot (run by the sync alarm).
                    val tu = thinnedUpload
                    if (tu != null) {
                        for (t in tu) io.github.vipemee.hopmap.sync.UploadPacer.defer(this, t)
                    } else {
                        io.github.vipemee.hopmap.sync.UploadPacer.defer(this, geojson)
                    }
                    LogFile.log(TAG, "cycle OK (recorded; uploaded at the next fixed slot)")
                } else {
                if (session != null) {
                    if (sync == null || session.groupId != currentGroupId) {
                        currentGroupId = session.groupId
                        sync = GroupSync.forSession(WebDavClient(), MlsEngines.forGroup(session.groupId), session, account) // A0-5
                        LogFile.log(TAG, "active session: group ${session.groupId.take(8)}… (${session.role})")
                    }
                    sync!!.publishPosition(this, geojson, currentGeojson = current)
                    val points = sync!!.syncPositions(this)
                    lastPointsJson = points.toString()
                    sync!!.purgeRetention()
                    LogFile.log(TAG, "cycle OK (group ${session.groupId.take(8)}…, ${points.length()} known position(s))")
                }
                // Private folder (HopMap/solo/) + systematic local cache: the personal trace.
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
                    io.github.vipemee.hopmap.pairing.Pairing.resealViewerIfDue(this, solo!!)
                } else {
                    LogFile.log(TAG, "cycle OK (solo, trace in the private folder)")
                }
                } // end of the movement-paced uploads
            } catch (e: Exception) {
                // Network unavailable: the position goes to the local queue, re-sent later.
                LogFile.log(TAG, "cycle error (position queued): ${e.message}")
                if (geojson == null) io.github.vipemee.hopmap.sync.CycleNotes.skipped(this, io.github.vipemee.hopmap.sync.CycleNotes.reasonOf(e)) // F5-2
                // No second getFreshLocation here (it cost another 15 s of GPS): if the fix
                // itself failed there is nothing to queue, the next cycle retries.
                if (geojson != null && accepted) {
                    PositionOutbox.enqueue(this, geojson)
                } else {
                    LogFile.log(TAG, "nothing to queue (no accepted position this cycle)")
                }
            }
            // Re-arm the wake-up alarm at every cycle: even if it was lost (Doze, kill),
            // the foreground loop keeps the daemon alive while the app process lives.
            // The alarm interval follows the same movement state as this loop.
            io.github.vipemee.hopmap.sync.StatusPublisher.answerIfWatched(this) // F6: the watch answer, then re-arm
            val interval = io.github.vipemee.hopmap.sync.WatchMode.capInterval(this, AdaptiveInterval.next(this, machine.state, SecureStore.loadIntervalPresets(this)))
            SecureStore.saveLastIntervalMs(this, interval)
            SecureStore.saveNextFixDueTs(this, System.currentTimeMillis() + interval)
            SyncScheduler.enqueue(this) // after the due time is stored: the alarm is armed for it
            LogFile.log(TAG, "next cycle in ${interval / 1000} s (state=${machine.state.label})")
            io.github.vipemee.hopmap.sync.CycleNotes.noteQuiet(this, machine.state)
            // Sleep until the next cycle OR until the significant-motion trigger fires:
            // when movement starts, the next point is taken immediately instead of waiting
            // for the full (possibly "stopped") interval.
            // F5-3: this wait is a coroutine timeout on the UPTIME clock, which stops while the CPU is
            // in deep sleep, so it can last far longer than asked. The sync alarm (wall clock, wakes
            // the phone) now runs the cycle when this loop is overdue and stores the next due time:
            // after each wait the loop re-reads that time and waits for the rest instead of cycling again.
            var wokeOnMotion = false // waits in slices against the STORED due time (the alarm or a watch lease may change it)
            while (!wokeOnMotion && coroutineContext.isActive) {
                val remaining = SecureStore.loadNextFixDueTs(this) - System.currentTimeMillis()
                if (remaining <= 1_000L) break
                val slice = minOf(remaining, SecureStore.loadServiceSliceMs(this))
                val w = motionWatcher
                if (w == null) kotlinx.coroutines.delay(slice) else wokeOnMotion = w.awaitTrigger(slice)
            }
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
        ContinuousGnss.stop(this)
        detector?.stop()
        motionWatcher?.stop()
        gaspReceiver?.let { runCatching { unregisterReceiver(it) } }
        gaspReceiver = null
        sensorThread?.quitSafely()
        sensorThread = null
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
            .setContentTitle("HopMap — location recording active")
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
