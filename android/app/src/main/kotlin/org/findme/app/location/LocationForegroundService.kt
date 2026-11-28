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
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import org.findme.app.auth.SecureStore
import org.findme.app.mls.MlsEngines
import org.findme.app.sync.GroupSync
import org.findme.app.sync.PositionOutbox
import org.findme.app.sync.SoloSync
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

/**
 * Service foreground de partage continu (foregroundServiceType="location", notification
 * persistante obligatoire). Boucle adaptative (ADR 10) : à chaque cycle, position courante
 * (LocationProvider) → GeoJSON RFC 7946 → chiffrement MLS → PUT pos/ + hist/, puis synchro
 * entrante (positions des autres membres + messages MLS relayés) et purge coopérative de
 * l'historique. Intervalle : 15–30 s en véhicule, 1–2 min à pied, 5–15 min à l'arrêt.
 * Aucun wakelock. En arrière-plan, WorkManager prendra le relais (étape suivante).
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

        /** Dernières positions connues (GeoJSON chiffré/déchiffré), pour la carte. */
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
    private var lastSpeed: Float? = null
    private var loopStarted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        LogFile.init(this)
        createNotificationChannel()
        detector = MovementDetector(this)
        detector?.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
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
        return START_STICKY
    }

    private suspend fun loop() {
        val engine = try {
            MlsEngines.get()
        } catch (e: Exception) {
            LogFile.log(TAG, "moteur MLS indisponible, arrêt: ${e.message}")
            shutdown()
            return
        }
        // La session est relue à CHAQUE cycle : si l'utilisateur recrée/rejoint un autre groupe
        // pendant que le service tourne, on reswitch de groupe au lieu de publier dans l'ancien.
        // Sans session de groupe mais avec un compte Murena : mode solo (ADR 15), la trace
        // personnelle est enregistrée dans FindMe/solo/ du compte.
        var currentGroupId: String? = null
        var sync: GroupSync? = null
        var solo: SoloSync? = null
        while (coroutineContext.isActive) {
            val session = SecureStore.loadGroupSession(this)
            val account = SecureStore.loadAccount(this)
            if (session == null && account == null) {
                LogFile.log(TAG, "ni groupe ni compte Murena — arrêt du service")
                shutdown()
                return
            }
            var geojson: String? = null
            try {
                val loc = LocationProvider.getFreshLocation(this)
                lastSpeed = if (loc.hasSpeed()) loc.speed else null
                geojson = LocationProvider.buildGeoJson(loc)
                // ADR 15 révisé : TOUTE position est d'abord enregistrée dans le dossier PRIVÉ
                // du compte Murena (FindMe/solo/) + le cache local systématique — c'est la trace
                // personnelle, identique en mode solo et en mode groupe.
                if (account != null) {
                    if (solo == null) {
                        val base = WebDavClient().findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                        solo = SoloSync.prepare(this, WebDavClient(), account, base, SecureStore.getOrCreateMemberId(this))
                    }
                    // Hors-ligne : on réexpédie d'abord la file d'attente dans le dossier privé.
                    PositionOutbox.flush(this) { pending -> solo!!.publishPosition(this, pending) }
                    solo!!.publishPosition(this, geojson)
                    solo!!.purgeRetention(SecureStore.loadUserRetentionDays(this))
                }
                // Dossier partagé du groupe : SEULE la dernière position y est publiée.
                if (session != null) {
                    if (sync == null || session.groupId != currentGroupId) {
                        currentGroupId = session.groupId
                        sync = GroupSync.forSession(WebDavClient(), engine, session, account)
                        LogFile.log(TAG, "session active: groupe ${session.groupId.take(8)}… (${session.role})")
                    }
                    sync!!.publishPosition(this, geojson)
                    val points = sync!!.syncPositions(this)
                    lastPointsJson = points.toString()
                    sync!!.purgeRetention()
                    LogFile.log(TAG, "cycle OK (groupe ${session.groupId.take(8)}…, ${points.length()} position(s) connue(s))")
                } else {
                    LogFile.log(TAG, "cycle OK (solo, trace dans le dossier privé)")
                }
            } catch (e: Exception) {
                // Réseau indisponible (ou serveur down) : la position part en file d'attente
                // locale et sera réexpédiée dès que Murena sera à nouveau joignable.
                LogFile.log(TAG, "cycle erreur (position en file d'attente): ${e.message}")
                val gj = geojson ?: try {
                    LocationProvider.buildGeoJson(LocationProvider.getFreshLocation(this))
                } catch (e2: Exception) {
                    null
                }
                if (gj != null) {
                    PositionOutbox.enqueue(this, gj)
                } else {
                    LogFile.log(TAG, "mise en file d'attente impossible: aucune position disponible")
                }
            }
            delay(AdaptiveInterval.next(detector?.moving ?: true, lastSpeed))
        }
    }

    private fun shutdown() {
        running = false
        loopStarted = false
        scope.cancel()
        detector?.stop()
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
                NotificationChannel(CHANNEL_ID, "Partage de position", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FindMe — enregistrement de position actif")
            .setContentText("Votre position chiffrée (MLS) est enregistrée sur Murena et/ou partagée avec votre groupe.")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .build()
    }
}
