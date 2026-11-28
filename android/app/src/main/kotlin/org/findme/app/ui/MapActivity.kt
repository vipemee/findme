package org.findme.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.findme.app.R
import org.findme.app.auth.SecureStore
import org.findme.app.databinding.ActivityMapBinding
import org.findme.app.location.LocationForegroundService
import org.findme.app.mls.InviteLink
import org.findme.app.mls.JoinPendingException
import org.findme.app.mls.MlsEngineUnavailableException
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.GroupRepository
import org.findme.app.sync.GroupSync
import org.findme.app.sync.PositionOutbox
import org.findme.app.sync.SoloSync
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile
import org.findme.app.webdav.WebDavClient
import org.json.JSONArray
import org.json.JSONObject
import org.maplibre.android.MapLibre
import org.maplibre.android.annotations.Marker
import org.maplibre.android.annotations.MarkerOptions
import org.maplibre.android.annotations.Polygon
import org.maplibre.android.annotations.PolygonOptions
import org.maplibre.android.annotations.Polyline
import org.maplibre.android.annotations.PolylineOptions
import org.maplibre.android.camera.CameraUpdateFactory
import org.maplibre.android.geometry.LatLng
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.Style
import java.util.Locale

/**
 * Écran d'accueil de l'app (launcher) : la carte des positions du groupe.
 *
 * - En-tête : pastille d'état du partage + menu (coller un lien d'invitation depuis le
 *   presse-papiers, gérer le groupe, paramètres).
 * - Bouton flottant bien visible en bas à droite pour démarrer/arrêter le partage de position.
 * - Les positions du groupe (déchiffrées MLS) sont synchronisées à l'ouverture et toutes les
 *   45 s tant que l'écran est visible, puis redessinées sur la carte.
 * - Sans session de groupe, l'app renvoie vers l'écran de configuration (HomeActivity).
 */
class MapActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MapActivity"
        private const val POLL_MS = 45_000L

        /** Passé par HomeActivity après une connexion Murena : démarre l'enregistrement solo. */
        const val EXTRA_AUTO_START_SOLO = "auto_start_solo"
    }

    private lateinit var binding: ActivityMapBinding
    private val dav = WebDavClient()
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pollJob: Job? = null

    private var map: MapLibreMap? = null
    private val markers = mutableListOf<Marker>()
    private val polygons = mutableListOf<Polygon>()
    private val lines = mutableListOf<Polyline>()
    /** Suivi auto de la position : désactivé dès que l'utilisateur déplace/zoome la carte. */
    private var userMovedCamera = false

    /** Dernière position propre publiée (ancre du suivi auto). */
    private var lastOwnLatLng: LatLng? = null

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)

        // Premier démarrage (ni compte Murena ni groupe) : la carte s'ouvre quand même (ADR 15)
        // avec la position courante de l'appareil, et une invitation à se connecter ou à
        // rejoindre un groupe est affichée.
        val freshInstall = SecureStore.loadGroupSession(this) == null &&
            SecureStore.loadAccount(this) == null &&
            SecureStore.loadPendingJoin(this) == null

        // Init du SDK natif AVANT l'inflation du layout (le MapView XML exige MapLibre initialisé).
        MapLibre.getInstance(this)
        binding = ActivityMapBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.mapView.onCreate(savedInstanceState)
        binding.mapView.getMapAsync { m ->
            map = m
            // Un déplacement manuel (doigt) ou un zoom manuel coupe le suivi auto.
            m.addOnCameraMoveStartedListener { reason ->
                if (reason == org.maplibre.android.maps.MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    userMovedCamera = true
                }
            }
            val styleJson = try {
                loadAsset("osm-style.json")
            } catch (e: Exception) {
                LogFile.log(TAG, "style illisible: ${e.message}")
                return@getMapAsync
            }
            m.setStyle(Style.Builder().fromJson(styleJson)) { refreshPositions() }
        }

        binding.fabShare.setOnClickListener { toggleSharing() }
        // Le bouton focus bascule entre la position live et « Ma trace » ; son icône reflète le mode.
        binding.fabFocus.setOnClickListener { toggleTrace() }
        updateShareUi()

        if (freshInstall) {
            showWelcomeDialog()
            showOwnPositionLocally()
        }
        // Connexion Murena fraîche sans groupe : démarre l'enregistrement de la trace solo.
        if (intent.getBooleanExtra(EXTRA_AUTO_START_SOLO, false) &&
            SecureStore.loadAccount(this) != null &&
            SecureStore.loadGroupSession(this) == null &&
            !SecureStore.loadSharingActive(this)
        ) {
            toggleSharing()
        }

        // Alarme périodique de synchro en arrière-plan + reprise du service foreground
        // si le partage était actif à la fermeture de l'app.
        SyncScheduler.enqueue(this)
        if (SecureStore.loadSharingActive(this)) {
            LocationForegroundService.start(this)
        }
    }

    /**
     * Premier démarrage : invite à se connecter à Murena (mode solo + admin de groupe) ou à
     * rejoindre un groupe avec un lien d'invitation.
     */
    private fun showWelcomeDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.welcome_title)
            .setMessage(R.string.welcome_message)
            .setPositiveButton(R.string.welcome_login) { _, _ ->
                startActivity(Intent(this, HomeActivity::class.java))
            }
            .setNegativeButton(R.string.welcome_join) { _, _ ->
                startActivity(Intent(this, HomeActivity::class.java))
            }
            .setNeutralButton(R.string.welcome_later, null)
            .show()
    }

    /**
     * Premier démarrage sans compte : affiche la position courante de l'appareil sur la carte
     * (en local uniquement, rien n'est enregistré tant qu'aucun compte Murena n'est connecté).
     * Dernière position connue affichée immédiatement, puis fix frais en arrière-plan.
     */
    private fun showOwnPositionLocally() {
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        reqPermissions.launch(perms.toTypedArray())
        drawLastKnownOwnPosition()
        uiScope.launch(Dispatchers.IO) {
            try {
                val loc = org.findme.app.location.LocationProvider.getFreshLocation(this@MapActivity, timeoutS = 6)
                val feature = org.findme.app.location.LocationProvider.buildGeoJson(loc)
                withContext(Dispatchers.Main) {
                    drawPoints(JSONArray().put(JSONObject(feature)))
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "position locale: ${e.message}")
            }
        }
    }

    /** Affiche immédiatement la dernière position connue (sans attendre le GPS). */
    private fun drawLastKnownOwnPosition() {
        val loc = org.findme.app.location.LocationProvider.lastKnown(this) ?: return
        val feature = org.findme.app.location.LocationProvider.buildGeoJson(loc)
        drawPoints(JSONArray().put(JSONObject(feature)))
        val c = JSONObject(feature).getJSONObject("geometry").getJSONArray("coordinates")
        lastOwnLatLng = LatLng(c.getDouble(1), c.getDouble(0))
        if (!userMovedCamera) {
            map?.moveCamera(CameraUpdateFactory.newLatLngZoom(lastOwnLatLng!!, 15.0))
        }
    }

    /** Bouton focus en mode live : centre la carte sur la position courante et réactive le suivi. */
    private fun focusOnMyPosition() {
        drawLastKnownOwnPosition()
        userMovedCamera = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val loc = org.findme.app.location.LocationProvider.getFreshLocation(this@MapActivity, timeoutS = 6)
                val feature = org.findme.app.location.LocationProvider.buildGeoJson(loc)
                withContext(Dispatchers.Main) {
                    val c = JSONObject(feature).getJSONObject("geometry").getJSONArray("coordinates")
                    lastOwnLatLng = LatLng(c.getDouble(1), c.getDouble(0))
                    map?.moveCamera(CameraUpdateFactory.newLatLngZoom(lastOwnLatLng!!, 16.0))
                    if (!traceMode) drawPoints(JSONArray().put(JSONObject(feature)))
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "focus: ${e.message}")
            }
        }
    }

    // --- Menu : coller un lien d'invitation, gérer le groupe, paramètres ---

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_map, menu)
        // La connexion Murena est proposée depuis le menu si aucun compte n'est enregistré.
        menu.findItem(R.id.action_login)?.isVisible = SecureStore.loadAccount(this) == null
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_refresh -> {
                refreshPositions()
                true
            }
            R.id.action_paste_invite -> {
                pasteInviteFromClipboard()
                true
            }
            R.id.action_login -> {
                startActivity(Intent(this, HomeActivity::class.java))
                true
            }
            R.id.action_manage_group -> {
                startActivity(Intent(this, HomeActivity::class.java))
                true
            }
            R.id.action_settings -> {
                startActivity(Intent(this, SettingsActivity::class.java))
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    /** Colle le presse-papiers et, si c'est un lien findme://join#…, rejoint le groupe. */
    private fun pasteInviteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip: ClipData? = cm.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrEmpty()) {
            Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_LONG).show()
            return
        }
        if (InviteLink.parse(text) == null) {
            Toast.makeText(this, R.string.clipboard_invalid, Toast.LENGTH_LONG).show()
            return
        }
        joinGroup(text)
    }

    // --- Partage de position : bouton flottant ---

    private val reqPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    // API 29+ : la localisation en arrière-plan se demande séparément.
                    reqBackgroundLocation.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                }
                SecureStore.saveSharingActive(this, true)
                LocationForegroundService.start(this)
                updateShareUi()
            } else {
                Toast.makeText(this, "Permission localisation refusée", Toast.LENGTH_LONG).show()
            }
        }

    private val reqBackgroundLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* best effort */ }

    private fun toggleSharing() {
        if (SecureStore.loadSharingActive(this)) {
            SecureStore.saveSharingActive(this, false)
            LocationForegroundService.stop(this)
            updateShareUi()
            return
        }
        val perms = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        reqPermissions.launch(perms.toTypedArray())
    }

    private fun updateShareUi() {
        val active = SecureStore.loadSharingActive(this)
        binding.fabShare.setImageResource(R.drawable.ic_my_location)
        binding.fabShare.backgroundTintList =
            ContextCompat.getColorStateList(this, if (active) R.color.sharing_on_color else R.color.sharing_off_color)
        binding.fabShare.contentDescription =
            getString(if (active) R.string.sharing_toggle_stop else R.string.sharing_toggle_start)
        updateStatusIcons()
    }

    /**
     * 3 petits indicateurs en haut de la carte : localisation disponible (permission +
     * provider allumé — toucher pour re-vérifier), compte Murena connecté, position partagée
     * avec au moins un groupe. Vert = OK, gris = non.
     */
    private fun updateStatusIcons() {
        // Icônes blanches sur pastille verte (OK) ou rouge (KO) : contraste fort sur la carte.
        fun setStatus(iv: android.widget.ImageView, ok: Boolean, descOk: Int, descKo: Int) {
            iv.setColorFilter(android.graphics.Color.WHITE)
            iv.background = ContextCompat.getDrawable(this, if (ok) R.drawable.status_dot_ok else R.drawable.status_dot_ko)
            iv.contentDescription = getString(if (ok) descOk else descKo)
        }

        val locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED && run {
            val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
            lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
        }
        setStatus(binding.ivLoc, locOk, R.string.status_loc, R.string.status_loc_off)
        binding.ivLoc.setImageResource(R.drawable.ic_my_location)
        binding.ivLoc.setOnClickListener {
            if (!locOk) {
                reqPermissions.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }
            updateStatusIcons()
        }

        val accountOk = SecureStore.loadAccount(this) != null
        setStatus(binding.ivAccount, accountOk, R.string.status_account, R.string.status_account_off)
        binding.ivAccount.setImageResource(R.drawable.ic_person)

        val groupOk = SecureStore.loadGroupSession(this) != null
        setStatus(binding.ivGroup, groupOk, R.string.status_group, R.string.status_group_off)
        binding.ivGroup.setImageResource(R.drawable.ic_group)
    }

    // --- Synchro des positions et affichage ---

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
        // Jointure en attente de validation par l'admin : HomeActivity la reprend et ouvrira
        // la carte dès que le Welcome arrivera.
        if (SecureStore.loadGroupSession(this) == null && SecureStore.loadPendingJoin(this) != null) {
            startActivity(Intent(this, HomeActivity::class.java))
        }
        invalidateOptionsMenu()
        updateShareUi()
        refreshPositions()
        pollJob = uiScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(POLL_MS)
                try {
                    syncOnce()
                } catch (e: Exception) {
                    LogFile.log(TAG, "poll sync: ${e.message}")
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
        binding.mapView.onPause()
    }

    /**
     * Rafraîchissement manuel (bouton toolbar) ou à l'ouverture : publie d'abord la position
     * courante de l'appareil (mise à jour immédiate sur la carte), puis resynchronise toutes
     * les positions et redessine.
     */
    private fun refreshPositions() {
        uiScope.launch(Dispatchers.IO) {
            try {
                // 1. Position courante publiée tout de suite (hors-ligne : file d'attente).
                // maxLastKnownAgeMs = 0 : rafraîchissement manuel = fix neuf demandé au GPS.
                try {
                    val loc = org.findme.app.location.LocationProvider.getFreshLocation(this@MapActivity, maxLastKnownAgeMs = 0L)
                    val geojson = org.findme.app.location.LocationProvider.buildGeoJson(loc)
                    val cc = JSONObject(geojson).getJSONObject("geometry").getJSONArray("coordinates")
                    lastOwnLatLng = LatLng(cc.getDouble(1), cc.getDouble(0))
                    val session = SecureStore.loadGroupSession(this@MapActivity)
                    val account = SecureStore.loadAccount(this@MapActivity)
                    // Dossier privé du compte : toute position y est enregistrée (trace).
                    if (account != null) {
                        val base = dav.findAccountBase(
                            account.server,
                            org.findme.app.webdav.DavCredentials.Account(account.loginName, account.appPassword),
                        )
                        val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
                        try {
                            solo.publishPosition(this@MapActivity, geojson)
                        } catch (e: Exception) {
                            PositionOutbox.enqueue(this@MapActivity, geojson)
                        }
                    }
                    // Dossier partagé du groupe : dernière position uniquement.
                    if (session != null) {
                        val sync = GroupSync.forSession(dav, MlsEngines.get(), session, account)
                        try {
                            sync.publishPosition(this@MapActivity, geojson)
                        } catch (e: Exception) {
                            PositionOutbox.enqueue(this@MapActivity, geojson)
                        }
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "refresh: position courante indisponible: ${e.message}")
                }
                // 2. Resynchro complète + redessin.
                val points = syncOnce()
                withContext(Dispatchers.Main) { drawPoints(points) }
            } catch (e: Exception) {
                LogFile.log(TAG, "refreshPositions: ${e.message}")
            }
        }
    }

    private suspend fun syncOnce(): JSONArray {
        val session = SecureStore.loadGroupSession(this@MapActivity)
        if (session != null) {
            val engine = MlsEngines.get()
            val sync = GroupSync.forSession(dav, engine, session, SecureStore.loadAccount(this@MapActivity))
            try {
                PositionOutbox.flush(this@MapActivity) { pending -> sync.publishPosition(this@MapActivity, pending) }
            } catch (e: Exception) {
                LogFile.log(TAG, "flush outbox: ${e.message}")
            }
            return sync.syncPositions(this@MapActivity, all = true) // carte = toutes les positions
        }
        // Mode solo : notre propre position enregistrée sur le compte Murena.
        val account = SecureStore.loadAccount(this@MapActivity) ?: return JSONArray()
        val base = dav.findAccountBase(
            account.server,
            org.findme.app.webdav.DavCredentials.Account(account.loginName, account.appPassword),
        )
        val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
        try {
            PositionOutbox.flush(this@MapActivity) { pending -> solo.publishPosition(this@MapActivity, pending) }
        } catch (e: Exception) {
            LogFile.log(TAG, "flush outbox solo: ${e.message}")
        }
        val current = solo.readCurrentPosition(this@MapActivity) ?: return JSONArray()
        return JSONArray().put(current)
    }

    // --- Trace personnelle (dossier privé du compte) : heatmap + frise temporelle ---

    private var traceMode = false
    private var tracePoints: JSONArray = JSONArray()
    private var highlightMarker: Marker? = null

    /** Bascule entre la vue « positions live » et la vue « ma trace » (heatmap + timeline). */
    private fun toggleTrace() {
        val account = SecureStore.loadAccount(this) ?: return
        traceMode = !traceMode
        // L'icône du bouton focus reflète le mode courant.
        binding.fabFocus.setImageResource(if (traceMode) R.drawable.ic_trace else R.drawable.ic_focus)
        binding.fabFocus.contentDescription = getString(if (traceMode) R.string.menu_trace else R.string.focus_my_position)
        if (!traceMode) {
            binding.llTracePanel.visibility = android.view.View.GONE
            highlightMarker?.let { map?.removeMarker(it) }
            highlightMarker = null
            userMovedCamera = false
            focusOnMyPosition()
            refreshPositions()
            return
        }
        uiScope.launch(Dispatchers.IO) {
            try {
                val base = dav.findAccountBase(
                    account.server,
                    org.findme.app.webdav.DavCredentials.Account(account.loginName, account.appPassword),
                )
                val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
                // Trace unique du compte (dossier privé FindMe/solo/ + cache local systématique) :
                // identique en mode solo et en mode groupe (ADR 15 révisé).
                val trace = solo.readTrace(this@MapActivity, SecureStore.loadUserRetentionDays(this@MapActivity))
                withContext(Dispatchers.Main) {
                    tracePoints = trace
                    drawHeatmap(trace)
                    setupTraceTimeline(trace)
                    Toast.makeText(this@MapActivity, getString(R.string.trace_points, trace.length()), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "trace erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    traceMode = false
                    Toast.makeText(this@MapActivity, "Erreur trace : ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Trace en ligne + heatmap : les positions temporelles sont reliées par des segments ;
     * les positions statiques sont filtrées (on ne garde que le premier et le dernier point
     * de chaque pile de points adjacents situés dans le cercle de précision, pour ne pas
     * fausser la carte de chaleur aux arrêts). Chaque segment est colorié selon la densité
     * de segments superposés (cellules ~500 m), normalisée par le max, sur une échelle
     * viridis (sûre pour les daltoniens).
     */
    private fun drawHeatmap(points: JSONArray) {
        val m = map ?: return
        for (marker in markers) m.removeMarker(marker)
        for (polygon in polygons) m.removePolygon(polygon)
        for (line in lines) m.removePolyline(line)
        markers.clear()
        polygons.clear()
        lines.clear()
        highlightMarker?.let { m.removeMarker(it) }
        highlightMarker = null

        if (points.length() == 0) return

        // Points triés par timestamp : (position, accuracy_m).
        val pts = mutableListOf<Pair<LatLng, Double>>()
        for (i in 0 until points.length()) {
            val f = points.getJSONObject(i)
            val c = f.getJSONObject("geometry").getJSONArray("coordinates")
            val acc = f.optJSONObject("properties")?.optDouble("accuracy_m", Double.NaN)
                ?.takeIf { !it.isNaN() } ?: 50.0
            pts.add(Pair(LatLng(c.getDouble(1), c.getDouble(0)), acc))
        }

        // Filtre statique : pile de points adjacents dans le cercle de précision -> premier + dernier.
        val filtered = mutableListOf<Pair<LatLng, Double>>()
        var first = pts[0]
        var last = pts[0]
        for (i in 1 until pts.size) {
            val p = pts[i]
            val acc = maxOf(first.second, p.second, 20.0)
            if (distanceM(first.first, p.first) <= acc) {
                last = p
            } else {
                filtered.add(first)
                if (last !== first) filtered.add(last)
                first = p
                last = p
            }
        }
        filtered.add(first)
        if (last !== first) filtered.add(last)

        // Densité de segments par cellule (~500 m).
        val cell = 0.005
        val cellCount = HashMap<String, Int>()
        val segCells = mutableListOf<List<String>>()
        for (i in 0 until filtered.size - 1) {
            val cells = rasterizeSegment(filtered[i].first, filtered[i + 1].first, cell)
            segCells.add(cells)
            for (c in cells) cellCount[c] = (cellCount[c] ?: 0) + 1
        }
        val maxCount = cellCount.values.maxOrNull()?.coerceAtLeast(1) ?: 1

        // Dessin des segments en semi-transparent : teinte fixe bleue, alpha = densité du
        // segment / max global — presque opaque au max, la carte reste visible dessous.
        for (i in 0 until segCells.size) {
            val segMax = segCells[i].maxOfOrNull { cellCount[it] ?: 0 } ?: 0
            val t = segMax.toDouble() / maxCount
            val alpha = (50 + 205 * t).toInt().coerceIn(50, 255) // 50 semi-transparent -> 255 opaque
            lines.add(
                m.addPolyline(
                    PolylineOptions()
                        .add(filtered[i].first, filtered[i + 1].first)
                        .color((alpha shl 24) or 0x2962FF)
                        .width(7f)
                )
            )
        }

        // Zoom pour voir TOUTE la trace d'un coup.
        val b = org.maplibre.android.geometry.LatLngBounds.Builder()
        for (p in filtered) b.include(p.first)
        try {
            m.moveCamera(CameraUpdateFactory.newLatLngBounds(b.build(), 60))
        } catch (e: Exception) {
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(filtered[0].first, 13.0))
        }
    }

    /** Distance haversine en mètres. */
    private fun distanceM(a: LatLng, b: LatLng): Double {
        val r = 6371000.0
        val dLat = Math.toRadians(b.latitude - a.latitude)
        val dLon = Math.toRadians(b.longitude - a.longitude)
        val h = Math.sin(dLat / 2) * Math.sin(dLat / 2) +
            Math.cos(Math.toRadians(a.latitude)) * Math.cos(Math.toRadians(b.latitude)) *
            Math.sin(dLon / 2) * Math.sin(dLon / 2)
        return 2 * r * Math.asin(Math.sqrt(h))
    }

    /** Cellules (~cell degrés) traversées par le segment [a]-[b]. */
    private fun rasterizeSegment(a: LatLng, b: LatLng, cell: Double): List<String> {
        val out = LinkedHashSet<String>()
        val d = distanceM(a, b)
        val steps = maxOf(1, (d / (cell * 111000.0) * 2).toInt())
        for (s in 0..steps) {
            val t = s.toDouble() / steps
            val lat = a.latitude + (b.latitude - a.latitude) * t
            val lon = a.longitude + (b.longitude - a.longitude) * t
            out.add("${(lat / cell).toInt()}_${(lon / cell).toInt()}")
        }
        return out.toList()
    }



    /** Frise temporelle : un SeekBar balaie la trace ; la position la plus proche est surlignée. */
    private fun setupTraceTimeline(points: JSONArray) {
        if (points.length() == 0) {
            binding.llTracePanel.visibility = android.view.View.GONE
            return
        }
        binding.llTracePanel.visibility = android.view.View.VISIBLE
        binding.seekTrace.max = points.length() - 1
        binding.seekTrace.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser && progress != seekBar?.progress) return
                highlightTracePoint(progress)
            }
            override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
        })
        binding.seekTrace.progress = points.length() - 1
        highlightTracePoint(points.length() - 1)
    }

    /** Surligne le point de la trace à l'index donné et affiche son horodatage. */
    private fun highlightTracePoint(index: Int) {
        if (index < 0 || index >= tracePoints.length()) return
        val m = map ?: return
        val f = tracePoints.getJSONObject(index)
        val c = f.getJSONObject("geometry").getJSONArray("coordinates")
        val ll = LatLng(c.getDouble(1), c.getDouble(0))
        val ts = formatLocalTs(f.optJSONObject("properties")?.optString("timestamp", "?") ?: "?")
        highlightMarker?.let { m.removeMarker(it) }
        highlightMarker = m.addMarker(
            MarkerOptions()
                .position(ll)
                .title(getString(R.string.trace_time_at, ts))
        )
        binding.tvTraceTime.text = getString(R.string.trace_time_at, ts)
    }

    /**
     * Affichage local : les horodatages sont stockés en UTC (ISO-8601 'Z') et affichés
     * selon le fuseau horaire de l'appareil (delta local).
     */
    private fun formatLocalTs(isoUtc: String): String {
        return try {
            val parser = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
                .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            val date = parser.parse(isoUtc) ?: return isoUtc
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                .apply { timeZone = java.util.TimeZone.getDefault() }
                .format(date)
        } catch (e: Exception) {
            isoUtc
        }
    }

    private fun drawPoints(points: JSONArray) {
        val m = map ?: return
        for (marker in markers) m.removeMarker(marker)
        for (polygon in polygons) m.removePolygon(polygon)
        for (line in lines) m.removePolyline(line)
        markers.clear()
        polygons.clear()
        lines.clear()

        val all = mutableListOf<LatLng>()
        try {
            for (i in 0 until points.length()) {
                val f = points.getJSONObject(i)
                val c = f.getJSONObject("geometry").getJSONArray("coordinates")
                val ll = LatLng(c.getDouble(1), c.getDouble(0))
                all.add(ll)

                val p = f.optJSONObject("properties")
                val title = formatLocalTs(p?.optString("timestamp", "?") ?: "?")
                val snippet = StringBuilder()
                if (p != null) {
                    val acc = p.optDouble("accuracy_m", Double.NaN)
                    if (!acc.isNaN()) {
                        snippet.append(String.format(Locale.US, "±%.0f m", acc))
                    }
                    if (p.has("provider")) {
                        snippet.append(" (").append(p.optString("provider")).append(")")
                    }
                }
                markers.add(m.addMarker(MarkerOptions().position(ll).title(title).snippet(snippet.toString())))

                // Cercle de certitude (accuracy en mètres) : toujours affiché, même pour une
                // précision médiocre (ex. fix réseau à plusieurs km).
                if (p != null) {
                    val acc = p.optDouble("accuracy_m", Double.NaN)
                    if (!acc.isNaN() && acc > 0) {
                        polygons.add(
                            m.addPolygon(
                                PolygonOptions()
                                    .addAll(circlePoints(ll, acc))
                                    .fillColor(0x2633AAFF)
                                    .strokeColor(0x9933AAFF.toInt())
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "affichage points erreur: ${e.message}")
        }

        // Suivi auto : à chaque nouvelle position, on recentre — sauf si l'utilisateur a
        // déplacé/zoomé la carte manuellement (le bouton focus réactive le suivi).
        if (!traceMode && !userMovedCamera) {
            val target = lastOwnLatLng ?: all.firstOrNull()
            if (target != null) {
                m.moveCamera(CameraUpdateFactory.newLatLngZoom(target, 15.0))
            }
        }
        if (all.isEmpty()) {
            Toast.makeText(this, R.string.no_positions, Toast.LENGTH_SHORT).show()
        }
    }

    // --- Rejointe via un lien d'invitation (menu « coller ») ---

    private fun joinGroup(link: String) {
        val invite = InviteLink.parse(link) ?: return
        SecureStore.loadGroupSession(this)?.let { current ->
            if (current.groupId == invite.groupId) {
                Toast.makeText(this, "Vous êtes déjà membre de ce groupe (${current.role}).", Toast.LENGTH_LONG).show()
                return
            }
        }
        Toast.makeText(this, R.string.syncing, Toast.LENGTH_SHORT).show()
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val memberId = SecureStore.getOrCreateMemberId(this@MapActivity)
                val session = GroupRepository(dav, engine).joinGroup(invite, memberId)
                SecureStore.saveGroupSession(this@MapActivity, session)
                SecureStore.saveMlsState(this@MapActivity, engine.exportState())
                LogFile.log(TAG, "groupe ${session.groupId} rejoint via lien collé, session persistée")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MapActivity, R.string.clipboard_joined, Toast.LENGTH_LONG).show()
                    updateShareUi()
                    refreshPositions()
                }
            } catch (e: MlsEngineUnavailableException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MapActivity, "Moteur MLS indisponible : ${e.message}", Toast.LENGTH_LONG).show()
                }
            } catch (e: JoinPendingException) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MapActivity, e.message, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "joinGroup erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MapActivity, "Erreur rejointe : ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Cercle de rayon radiusM autour de center, rendu en polygone (48 sommets + anneau fermé). */
    private fun circlePoints(center: LatLng, radiusM: Double): List<LatLng> {
        val pts = mutableListOf<LatLng>()
        val n = 48
        val lat0 = Math.toRadians(center.latitude)
        val lon0 = Math.toRadians(center.longitude)
        val dr = radiusM / 6371000.0
        for (i in 0 until n) {
            val brng = 2 * Math.PI * i / n
            val lat = Math.asin(
                Math.sin(lat0) * Math.cos(dr) +
                    Math.cos(lat0) * Math.sin(dr) * Math.cos(brng)
            )
            val lon = lon0 + Math.atan2(
                Math.sin(brng) * Math.sin(dr) * Math.cos(lat0),
                Math.cos(dr) - Math.sin(lat0) * Math.sin(lat)
            )
            pts.add(LatLng(Math.toDegrees(lat), Math.toDegrees(lon)))
        }
        pts.add(pts[0])
        return pts
    }

    private fun loadAsset(name: String): String {
        assets.open(name).use { input ->
            return String(input.readBytes(), Charsets.UTF_8)
        }
    }

    override fun onStart() {
        super.onStart()
        binding.mapView.onStart()
    }

    override fun onStop() {
        super.onStop()
        binding.mapView.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        binding.mapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        binding.mapView.onSaveInstanceState(outState)
    }
}
