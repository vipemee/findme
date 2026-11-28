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
    private var cameraMoved = false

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
            val styleJson = try {
                loadAsset("osm-style.json")
            } catch (e: Exception) {
                LogFile.log(TAG, "style illisible: ${e.message}")
                return@getMapAsync
            }
            m.setStyle(Style.Builder().fromJson(styleJson)) { refreshPositions() }
        }

        binding.fabShare.setOnClickListener { toggleSharing() }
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
        uiScope.launch(Dispatchers.IO) {
            try {
                val loc = org.findme.app.location.LocationProvider.getFreshLocation(this@MapActivity)
                val feature = org.findme.app.location.LocationProvider.buildGeoJson(loc)
                withContext(Dispatchers.Main) {
                    drawPoints(JSONArray().put(JSONObject(feature)))
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "position locale: ${e.message}")
            }
        }
    }

    // --- Menu : coller un lien d'invitation, gérer le groupe, paramètres ---

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_map, menu)
        // Mode solo disponible dès qu'un compte Murena est connecté ; la connexion est
        // proposée sinon.
        menu.findItem(R.id.action_trace)?.isVisible = SecureStore.loadAccount(this) != null
        menu.findItem(R.id.action_login)?.isVisible = SecureStore.loadAccount(this) == null
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_paste_invite -> {
                pasteInviteFromClipboard()
                true
            }
            R.id.action_trace -> {
                toggleTrace()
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
        val scope = when {
            SecureStore.loadGroupSession(this) != null -> SecureStore.loadGroupSession(this)!!.groupName
            SecureStore.loadAccount(this) != null -> getString(R.string.solo_scope)
            else -> getString(R.string.not_connected_scope)
        }
        binding.tvStatusChip.text = if (active) {
            getString(R.string.sharing_on) + " · " + scope
        } else {
            getString(R.string.sharing_off) + " · " + scope
        }
        binding.tvStatusChip.setBackgroundColor(
            ContextCompat.getColor(this, if (active) R.color.sharing_on_color else R.color.sharing_off_color)
        )
        binding.fabShare.setImageResource(R.drawable.ic_my_location)
        binding.fabShare.backgroundTintList =
            ContextCompat.getColorStateList(this, if (active) R.color.sharing_on_color else R.color.sharing_off_color)
        binding.fabShare.contentDescription =
            getString(if (active) R.string.sharing_toggle_stop else R.string.sharing_toggle_start)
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

    /** Synchronise toutes les positions du groupe (all = true) et redessine la carte. */
    private fun refreshPositions() {
        uiScope.launch(Dispatchers.IO) {
            try {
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
            return sync.syncPositions(this@MapActivity, all = true) // carte = toutes les positions
        }
        // Mode solo : notre propre position enregistrée sur le compte Murena.
        val account = SecureStore.loadAccount(this@MapActivity) ?: return JSONArray()
        val base = dav.findAccountBase(
            account.server,
            org.findme.app.webdav.DavCredentials.Account(account.loginName, account.appPassword),
        )
        val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
        val current = solo.readCurrentPosition(this@MapActivity) ?: return JSONArray()
        return JSONArray().put(current)
    }

    // --- Trace personnelle (mode solo, ADR 15) ---

    private var traceMode = false
    private var traceLine: Polyline? = null

    /** Bascule entre la vue « positions » et la vue « ma trace » (historique solo en polyline). */
    private fun toggleTrace() {
        val account = SecureStore.loadAccount(this) ?: return
        traceMode = !traceMode
        if (!traceMode) {
            traceLine?.let { map?.removePolyline(it) }
            traceLine = null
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
                val trace = solo.readTrace(this@MapActivity, SecureStore.loadUserRetentionDays(this@MapActivity))
                withContext(Dispatchers.Main) {
                    drawPoints(trace)
                    drawTraceLine(trace)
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

    /** Dessine la trace solo sous forme de polyline (en plus des marqueurs dessinés par drawPoints). */
    private fun drawTraceLine(points: JSONArray) {
        val m = map ?: return
        traceLine?.let { m.removePolyline(it) }
        val latLngs = mutableListOf<LatLng>()
        for (i in 0 until points.length()) {
            val c = points.getJSONObject(i).getJSONObject("geometry").getJSONArray("coordinates")
            latLngs.add(LatLng(c.getDouble(1), c.getDouble(0)))
        }
        if (latLngs.size >= 2) {
            traceLine = m.addPolyline(PolylineOptions().addAll(latLngs).color(0xFF33AAFF.toInt()).width(6f))
        }
    }

    private fun drawPoints(points: JSONArray) {
        val m = map ?: return
        for (marker in markers) m.removeMarker(marker)
        for (polygon in polygons) m.removePolygon(polygon)
        markers.clear()
        polygons.clear()

        val all = mutableListOf<LatLng>()
        try {
            for (i in 0 until points.length()) {
                val f = points.getJSONObject(i)
                val c = f.getJSONObject("geometry").getJSONArray("coordinates")
                val ll = LatLng(c.getDouble(1), c.getDouble(0))
                all.add(ll)

                val p = f.optJSONObject("properties")
                val title = p?.optString("timestamp", "?") ?: "?"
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

                // Cercle de certitude (accuracy en mètres), lisible seulement ≤ 1 km.
                if (p != null) {
                    val acc = p.optDouble("accuracy_m", Double.NaN)
                    if (!acc.isNaN() && acc <= 1000) {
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

        if (all.isNotEmpty() && !cameraMoved) {
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(all[0], 15.0))
            cameraMoved = true
        }
        if (all.isEmpty()) {
            Toast.makeText(this, R.string.no_positions, Toast.LENGTH_SHORT).show()
        } else {
            binding.tvStatusChip.text =
                binding.tvStatusChip.text.toString().substringBefore(" · ") + " · " +
                    getString(R.string.positions_count, all.size)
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
