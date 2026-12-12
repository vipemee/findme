package io.github.vipemee.hopmap.ui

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
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.doOnPreDraw
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.vipemee.hopmap.R
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.databinding.ActivityMapBinding
import io.github.vipemee.hopmap.location.LocationForegroundService
import io.github.vipemee.hopmap.mls.InviteLink
import io.github.vipemee.hopmap.mls.JoinPendingException
import io.github.vipemee.hopmap.mls.MlsEngineUnavailableException
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.mls.GroupRepository
import io.github.vipemee.hopmap.sync.GroupSync
import io.github.vipemee.hopmap.sync.PositionOutbox
import io.github.vipemee.hopmap.sync.SoloSync
import io.github.vipemee.hopmap.sync.SyncScheduler
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.WebDavClient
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
 * App home screen (launcher): the map of the group's positions.
 *
 * - Header: sharing status chip + menu (manage the group, account, settings).
 * - Highly visible floating button at the bottom right to start/stop location sharing.
 * - The group's positions (MLS-decrypted) are synced on open and every
 *   20 s (setting) while the screen is visible, then redrawn on the map.
 * - Without a group session, the app redirects to the setup screen (HomeActivity).
 */
class MapActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "MapActivity"
        @Volatile private var bouncedToHomeForJoin = false
        private const val SRC_TRACE_HEAT = "trace-heat"
        private const val SRC_TRACE_LINK = "trace-link"
        private const val LYR_TRACE_HEAT = "trace-heat-line"
        private const val LYR_TRACE_LINK = "trace-link-line"
        private const val SRC_TRACE_DETAIL = "trace-detail"
        private const val LYR_TRACE_DETAIL = "trace-detail-line"

        /** Passed by HomeActivity after a Murena sign-in: starts solo recording. */
        const val EXTRA_AUTO_START_SOLO = "auto_start_solo"
    }

    private lateinit var binding: ActivityMapBinding
    private lateinit var mapView: org.maplibre.android.maps.MapView
    private val dav = WebDavClient()
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var pollJob: Job? = null

    private var map: MapLibreMap? = null
    private val markers = mutableListOf<Marker>()

    /** One line of the "Phones and people" panel: a device shown (or hidden) on the map. */
    private data class DeviceRow(val key: String, val styleIdx: Int, val ll: LatLng, val ts: Long, val label: String)
    private val deviceRows = mutableListOf<DeviceRow>()
    private var hiddenDevices: Set<String> = emptySet()
    private var lastPoints: JSONArray = JSONArray()

    private fun showPhonesPanel() {
        val gid = SecureStore.loadGroupSession(this)?.groupId ?: ""
        val pad = (16 * resources.displayMetrics.density).toInt()
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this).setTitle(R.string.phones_title).setView(box)
            .setPositiveButton(android.R.string.ok, null).create()
        if (deviceRows.isEmpty()) {
            box.addView(TextView(this).apply { setText(R.string.phones_none) })
        }
        for (row in deviceRows) {
            val st = AnimalStyles.style(row.styleIdx)
            val line = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
            line.addView(ImageView(this).apply {
                setImageBitmap(AnimalStyles.bitmap(row.styleIdx, resources.displayMetrics.density * 1.2f))
                contentDescription = st.name
            })
            val label = TextView(this).apply {
                text = row.label + "\n" + st.name + (lastSeenLabel(row.ts)?.let { " · $it" } ?: "")
                setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
                setOnClickListener {
                    map?.animateCamera(CameraUpdateFactory.newLatLngZoom(row.ll, 16.0))
                    userMovedCamera = true
                    dialog.dismiss()
                }
            }
            line.addView(label, android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            line.addView(androidx.appcompat.widget.SwitchCompat(this).apply {
                isChecked = row.key !in hiddenDevices
                contentDescription = getString(R.string.phones_show)
                setOnCheckedChangeListener { _, on ->
                    val h = SecureStore.loadHiddenDevices(this@MapActivity, gid).toMutableSet()
                    if (on) h.remove(row.key) else h.add(row.key)
                    SecureStore.saveHiddenDevices(this@MapActivity, gid, h)
                    drawPoints(lastPoints)
                }
            })
            box.addView(line)
        }
        dialog.show()
    }
    private val polygons = mutableListOf<Polygon>()
    private val lines = mutableListOf<Polyline>()
    /** Auto-follow of the position: disabled as soon as the user pans/zooms the map. */
    private var userMovedCamera = false

    /** Last published own position (anchor of auto-follow). */
    private var lastOwnLatLng: LatLng? = null

    override fun onDestroy() {
        uiScope.cancel()
        // Native MapLibre resources leak on every rotation/recreate without this.
        if (::mapView.isInitialized) mapView.onDestroy()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)

        // Startup state reads (EncryptedSharedPreferences) are done OFF the main thread
        // below (StrictMode/ANR): freshInstall etc. are computed in the IO block at the end.

        binding = ActivityMapBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Init the native SDK + create the MapView only AFTER the first frame is drawn:
        // MapLibre's native-lib load reads tens of MB from the APK on the main thread and
        // blocked onCreate long enough to trigger "App not responding" at startup.
        binding.mapContainer.doOnPreDraw {
            MapLibre.getInstance(this)
            mapView = org.maplibre.android.maps.MapView(this)
            binding.mapContainer.addView(mapView)
            mapView.onCreate(savedInstanceState)
            // Created after the first frame: onStart/onResume already ran without it —
            // replay the lifecycle calls it missed.
            val st = lifecycle.currentState
            if (st.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) mapView.onStart()
            if (st.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) mapView.onResume()
            initMap()
        }

        // NOTE: no SecureStore (EncryptedSharedPreferences = Keystore disk I/O) on the main
        // thread here — the one-time migration and the onboarding check run in the IO block
        // below (they caused the "App not responding" ANR, see hopmap.log StrictMode entries).

        binding.fabShare.setOnClickListener { toggleSharing() }
        // Two separate mode buttons: live position (refresh + focus) and trace.
        binding.fabFocus.setOnClickListener { showLive() }
        binding.fabPhones.setOnClickListener { showPhonesPanel() }
        binding.fabTrace.setOnClickListener { showTrace() }
        updateFabUi()
        updateShareUi()

        // All startup state reads (EncryptedSharedPreferences = disk+Keystore) run on IO,
        // never on the main thread (StrictMode violations / ANR); UI decisions hop back to main.
        uiScope.launch(Dispatchers.IO) {
            // First launch (no Murena account, no group): the map still opens (ADR 15)
            // with the device's current position, and an invitation to sign in or
            // join a group is shown.
            val freshInstall = SecureStore.loadGroupSession(this@MapActivity) == null &&
                SecureStore.loadAccount(this@MapActivity) == null &&
                SecureStore.loadPendingJoin(this@MapActivity) == null
            val welcomeShown = SecureStore.isWelcomeShown(this@MapActivity)
            // Fresh Murena sign-in without a group: start recording the solo trace.
            // The extra is consumed immediately so a restored intent (process death)
            // cannot re-enable recording after the user turned it OFF.
            val autoStartSolo = intent.getBooleanExtra(EXTRA_AUTO_START_SOLO, false)
            intent.removeExtra(EXTRA_AUTO_START_SOLO)
            val hasAccount = SecureStore.loadAccount(this@MapActivity) != null
            val hasSession = SecureStore.loadGroupSession(this@MapActivity) != null
            val sharing = SecureStore.loadSharingActive(this@MapActivity)
            val helpShown = SecureStore.loadHelpTourShown(this@MapActivity)
            // One-time trace migration is disk+CPU work: IO too.
            migrateFilteredTraceOnce()
            // Periodic background sync alarm + foreground service restart
            // if sharing was active when the app closed.
            SyncScheduler.enqueue(this@MapActivity)
            // Startup check of the settings required for background operation
            // (reads SecureStore: IO thread).
            val onboardingDismissed = SecureStore.loadOnboardingDismissed(this@MapActivity)
            withContext(Dispatchers.Main) {
                if (!onboardingDismissed) OnboardingChecker.maybePrompt(this@MapActivity)
                sharingActive = sharing
                if (freshInstall) {
                    if (!welcomeShown) {
                        // True first launch only: ask permissions and start recording + welcome dialog.
                        showOwnPositionLocally()
                        showWelcomeDialog()
                    } else {
                        // Local-only user who already dismissed the welcome: never auto-start
                        // recording again (an explicit OFF must survive relaunches).
                        drawLastKnownOwnPosition()
                    }
                }
                if (autoStartSolo && hasAccount && !hasSession && !sharing) {
                    toggleSharing()
                }
                // Guided tour, shown once.
                if (!helpShown) {
                    showGuidedTour()
                }
                if (sharing) {
                    LocationForegroundService.start(this@MapActivity)
                }
                updateShareUi()
            }
        }
    }

    /**
     * One-time migration: replays the display policy over the RAW history (time-ordered)
     * and rebuilds the FILTERED trace = the sequence of points that were the displayed
     * "current position" at their time.
     */
    private fun migrateFilteredTraceOnce() {
        if (SecureStore.loadFilteredTraceRebuilt(this)) return
        SecureStore.saveFilteredTraceRebuilt(this, true)
        try {
            val raw = SecureStore.loadOwnTraceRaw(this)
            if (raw.length() == 0) return
            val pts = (0 until raw.length())
                .map { raw.optJSONObject(it) ?: return@map null }
                .filterNotNull()
                .filter { !it.isNull("geometry") } // skip trace events (wake-ups, movement changes…)
                .sortedBy { it.optJSONObject("properties")?.optString("timestamp", "") ?: "" }
            val filtered = JSONArray()
            var prev: String? = null
            for (p in pts) {
                val gj = p.toString()
                if (prev != null && io.github.vipemee.hopmap.location.PositionPolicy.keepPrevious(this@MapActivity, prev, gj)) {
                    // Kept: re-stamp the last displayed point with the replaced fix's datetime.
                    if (filtered.length() > 0) {
                        val restamped = io.github.vipemee.hopmap.location.PositionPolicy.displayedCurrent(this@MapActivity, prev, gj)
                        filtered.put(filtered.length() - 1, JSONObject(restamped))
                    }
                } else {
                    filtered.put(JSONObject(gj))
                    prev = gj
                }
            }
            SecureStore.saveOwnTrace(this, filtered)
            LogFile.log(TAG, "filtered trace rebuilt from raw history: ${filtered.length()} / ${pts.size} points kept")
        } catch (e: Exception) {
            LogFile.log(TAG, "migrateFilteredTraceOnce error: ${e.message}")
        }
    }

    /**
     * First launch: invite to sign in to Murena (solo mode + group admin) or to
     * join a group with an invite link.
     */
    private fun showWelcomeDialog() {
        // Shown once: any dismissal (Later, a choice, back) marks it as seen.
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.welcome_title)
            .setMessage(R.string.welcome_message)
            .setPositiveButton(R.string.welcome_login) { _, _ ->
                startActivity(Intent(this, AccountActivity::class.java))
            }
            .setNegativeButton(R.string.welcome_join) { _, _ ->
                startActivity(Intent(this, HomeActivity::class.java))
            }
            .setNeutralButton(R.string.welcome_later, null)
            .show()
        dialog.setOnDismissListener { SecureStore.setWelcomeShown(this) }
    }

    /**
     * Guided tour (shown once, also reachable from the Help menu): create a group,
     * invite other users, see their positions on the map.
     */
    private fun showGuidedTour(step: Int = 0) {
        val steps = listOf(
            R.string.tour_step_1,
            R.string.tour_step_2,
            R.string.tour_step_3,
            R.string.tour_step_4,
            R.string.tour_step_5,
        )
        if (step >= steps.size) {
            SecureStore.saveHelpTourShown(this, true)
            return
        }
        val last = step == steps.size - 1
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.tour_title, step + 1, steps.size))
            .setMessage(getString(steps[step]))
            .setPositiveButton(getString(if (last) R.string.tour_done else R.string.tour_next)) { _, _ ->
                showGuidedTour(step + 1)
            }
            .setNeutralButton(getString(R.string.tour_skip)) { _, _ ->
                SecureStore.saveHelpTourShown(this, true)
            }
            .setOnDismissListener { SecureStore.saveHelpTourShown(this, true) }
            .show()
    }

    /**
     * First launch without an account: show the device's current position on the map
     * (locally only, nothing is recorded until a Murena account is signed in).
     * Last known position shown immediately, then a fresh fix in the background.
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
                // F8: coarse provisional fixes are never drawn; the definitive position only.
                val loc = io.github.vipemee.hopmap.location.LocationProvider.getFreshLocation(this@MapActivity)
                val feature = definitiveForDisplay(io.github.vipemee.hopmap.location.LocationProvider.buildGeoJson(loc))
                if (feature != null) {
                    withContext(Dispatchers.Main) {
                        drawPoints(JSONArray().put(JSONObject(feature)))
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "local position: ${e.message}")
            }
        }
    }

    /**
     * Shows the last known position immediately (without waiting for GPS).
     * lastKnown() can block up to a few seconds (Tasks.await on the fused provider),
     * so it MUST NOT run on the main thread (ANR): the lookup runs on IO, the drawing
     * hops back to the main thread.
     */
    /**
     * F8: what the map may show as "my position": the last DEFINITIVE position (the one that
     * passed the acceptance rule, stored with the trace). The system's last-known fix is only a
     * fallback when we have none yet, and only if it is precise enough (never a coarse circle).
     */
    private fun definitiveOwnFeature(): String? {
        SecureStore.loadOwnLastPosition(this)?.let { return it }
        val loc = io.github.vipemee.hopmap.location.LocationProvider.lastKnown(this) ?: return null
        if (!loc.hasAccuracy() || loc.accuracy > SecureStore.loadMaxAccuracyM(this)) return null
        return definitiveForDisplay(io.github.vipemee.hopmap.location.LocationProvider.buildGeoJson(loc))
    }

    /** A fresh fix may be displayed only if the acceptance rule passes (evaluated, not recorded). */
    private fun definitiveForDisplay(feature: String): String? {
        val verdict = io.github.vipemee.hopmap.location.PositionGate.check(this, feature, commit = false)
        return if (verdict.accepted) feature else SecureStore.loadOwnLastPosition(this)
    }

    private fun drawLastKnownOwnPosition() {
        uiScope.launch(Dispatchers.IO) {
            val feature = definitiveOwnFeature() ?: return@launch
            withContext(Dispatchers.Main) {
                drawPoints(JSONArray().put(JSONObject(feature)))
                val c = JSONObject(feature).getJSONObject("geometry").getJSONArray("coordinates")
                lastOwnLatLng = LatLng(c.getDouble(1), c.getDouble(0))
                if (!userMovedCamera) {
                    map?.moveCamera(CameraUpdateFactory.newLatLngZoom(lastOwnLatLng!!, 15.0))
                }
            }
        }
    }

    /** Focus button in live mode: centers the map on the current position and re-enables follow. */
    private fun focusOnMyPosition() {
        drawLastKnownOwnPosition()
        userMovedCamera = false
        uiScope.launch(Dispatchers.IO) {
            try {
                setRefreshing(true)
                val loc = io.github.vipemee.hopmap.location.LocationProvider.getFreshLocation(this@MapActivity)
                val feature = definitiveForDisplay(io.github.vipemee.hopmap.location.LocationProvider.buildGeoJson(loc))
                    ?: return@launch
                withContext(Dispatchers.Main) {
                    val c = JSONObject(feature).getJSONObject("geometry").getJSONArray("coordinates")
                    lastOwnLatLng = LatLng(c.getDouble(1), c.getDouble(0))
                    map?.moveCamera(CameraUpdateFactory.newLatLngZoom(lastOwnLatLng!!, 16.0))
                    if (!traceMode) drawPoints(JSONArray().put(JSONObject(feature)))
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "focus: ${e.message}")
            } finally {
                setRefreshing(false)
            }
        }
    }

    // --- Menu: paste an invite link, manage the group, settings ---

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_map, menu)
        // The account entry is always visible (person icon): it opens the account/login
        // screen whether signed in or not.
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_login -> {
                startActivity(Intent(this, AccountActivity::class.java))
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
            R.id.action_help -> {
                showGuidedTour()
                true
            }
            R.id.action_about -> {
                val versionName = try {
                    packageManager.getPackageInfo(packageName, 0).versionName
                } catch (e: Exception) {
                    "?"
                }
                val versionCode = try {
                    packageManager.getPackageInfo(packageName, 0).longVersionCode
                } catch (e: Exception) {
                    0L
                }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(R.string.menu_about)
                    .setMessage(getString(R.string.about_message, versionName, versionCode))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // --- Location sharing: floating button ---

    private val reqPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            LogFile.log(TAG, "permission result: $result")
            try {
                if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                    LogFile.log(TAG, "fine location GRANTED, enabling sharing")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                        != PackageManager.PERMISSION_GRANTED
                    ) {
                        // API 29+: background location is requested separately.
                        LogFile.log(TAG, "requesting background location separately")
                        reqBackgroundLocation.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                    }
                    sharingActive = true
                    // SecureStore = Keystore disk I/O: never on the main thread (ANR).
                    uiScope.launch(Dispatchers.IO) {
                        try {
                            SecureStore.saveSharingActive(this@MapActivity, true)
                            SecureStore.logEvent(this@MapActivity, "recording_on")
                            SyncScheduler.enqueue(this@MapActivity) // movement-based interval from the settings while sharing is active
                        } catch (e: Exception) {
                            LogFile.log(TAG, "post-grant IO failed: ${e.stackTraceToString()}")
                        }
                    }
                    LogFile.log(TAG, "starting foreground service")
                    try {
                        LocationForegroundService.start(this)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "startForegroundService failed: ${e.stackTraceToString()}")
                    }
                    updateShareUi()
                    Toast.makeText(this, R.string.sharing_started_msg, Toast.LENGTH_LONG).show()
                    LogFile.log(TAG, "sharing enabled OK")
                } else {
                    LogFile.log(TAG, "location permission DENIED")
                    Toast.makeText(this, "Location permission denied", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                // Never let the permission callback kill the activity: log the full trace.
                LogFile.log(TAG, "permission callback crashed: ${e.stackTraceToString()}")
                Toast.makeText(this, "Could not start sharing (see hopmap.log)", Toast.LENGTH_LONG).show()
            }
        }

    private val reqBackgroundLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* best effort */ }

    private fun toggleSharing() {
        // Use the in-memory flag (loaded off-main-thread at startup): reading
        // SecureStore here would do Keystore disk I/O on the main thread (ANR).
        if (sharingActive) {
            sharingActive = false
            // SecureStore = Keystore disk I/O: never on the main thread (ANR).
            uiScope.launch(Dispatchers.IO) {
                try {
                    SecureStore.saveSharingActive(this@MapActivity, false)
                    SecureStore.logEvent(this@MapActivity, "recording_off")
                    SyncScheduler.enqueue(this@MapActivity) // sharing off: cancels the background alarm
                } catch (e: Exception) {
                    LogFile.log(TAG, "stop-sharing IO failed: ${e.stackTraceToString()}")
                }
            }
            LocationForegroundService.stop(this)
            // Remove our shared position from the group folder so the group does not
            // keep showing a stale point with an aging timestamp (best effort).
            val session = SecureStore.loadGroupSession(this)
            if (session != null) {
                uiScope.launch(Dispatchers.IO) {
                    try {
                        GroupSync.forSession(dav, MlsEngines.forGroup(session.groupId), session, SecureStore.loadAccount(this@MapActivity))
                            .deleteOwnPosition()
                    } catch (e: Exception) {
                        LogFile.log(TAG, "stop sharing: could not remove shared position: ${e.message}")
                    }
                }
            }
            updateShareUi()
            Toast.makeText(this, R.string.sharing_stopped_msg, Toast.LENGTH_LONG).show()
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
        val active = sharingActive
        binding.fabShare.setImageResource(R.drawable.ic_my_location)
        binding.fabShare.backgroundTintList =
            ContextCompat.getColorStateList(this, if (active) R.color.sharing_on_color else R.color.sharing_off_color)
        binding.fabShare.contentDescription =
            getString(if (active) R.string.sharing_toggle_stop else R.string.sharing_toggle_start)
        updateStatusIcons()
    }

    /**
     * 3 small indicators at the top of the map: location available (permission +
     * provider on — tap to re-check), Murena account signed in, position shared
     * with at least one group. The MEANINGFUL icon is always shown (white on a dot);
     * the state is given by the dot color on the Okabe-Ito colorblind-safe palette
     * (blue #0072B2 = OK, orange #E69F00 = issue). Tap shows a detailed explanation.
     */
    private fun updateStatusIcons() {
        // The icon itself always stays; state is shown by SHAPE: filled dot when true,
        // grey dot + STRIKETHROUGH over the icon when false (colorblind-friendly, no color code).
        fun setStatus(iv: android.widget.ImageView, ok: Boolean, icon: Int, descOk: Int, descKo: Int) {
            if (ok) {
                iv.setImageResource(icon)
                iv.setColorFilter(android.graphics.Color.WHITE)
                iv.alpha = 1.0f
                iv.background = ContextCompat.getDrawable(this, R.drawable.status_dot_ok)
            } else {
                val base = ContextCompat.getDrawable(this, icon)!!
                val strike = ContextCompat.getDrawable(this, R.drawable.ic_strike)!!
                iv.setImageDrawable(android.graphics.drawable.LayerDrawable(arrayOf(base, strike)))
                iv.setColorFilter(android.graphics.Color.WHITE)
                iv.alpha = 0.75f
                iv.background = ContextCompat.getDrawable(this, R.drawable.status_dot_off)
            }
            iv.contentDescription = getString(if (ok) descOk else descKo)
        }

        val locOk = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED && run {
            val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled // master location switch
            } else {
                lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
            }
        }
        setStatus(binding.ivLoc, locOk, R.drawable.ic_my_location, R.string.status_loc, R.string.status_loc_off)
        binding.ivLoc.setOnClickListener {
            Toast.makeText(this, getString(if (locOk) R.string.status_tip_loc_on else R.string.status_tip_loc_off), Toast.LENGTH_LONG).show()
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

        // SecureStore = Keystore disk I/O: account/session loads go to IO, icons hop back to main.
        uiScope.launch(Dispatchers.IO) {
            val account = SecureStore.loadAccount(this@MapActivity)
            val session = SecureStore.loadGroupSession(this@MapActivity)
            withContext(Dispatchers.Main) {
                val accountOk = account != null
                setStatus(binding.ivAccount, accountOk, R.drawable.ic_person, R.string.status_account, R.string.status_account_off)
                binding.ivAccount.setOnClickListener {
                    val a = account
                    val msg = if (a != null) {
                        this@MapActivity.getString(R.string.status_tip_account_on, a.loginName)
                    } else {
                        this@MapActivity.getString(R.string.status_tip_account_off)
                    }
                    Toast.makeText(this@MapActivity, msg, Toast.LENGTH_LONG).show()
                }

                val groupOk = session != null
                setStatus(binding.ivGroup, groupOk, R.drawable.ic_group, R.string.status_group, R.string.status_group_off)
                binding.ivGroup.setOnClickListener {
                    val s = session
                    val msg = if (s != null) {
                        this@MapActivity.getString(R.string.status_tip_group_on, s.groupName.ifEmpty { s.groupId.take(8) })
                    } else {
                        this@MapActivity.getString(R.string.status_tip_group_off)
                    }
                    Toast.makeText(this@MapActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // --- Position sync and display ---

    override fun onResume() {
        super.onResume()
        if (::mapView.isInitialized) mapView.onResume()
        // Join pending admin approval: HomeActivity resumes it and will open
        // the map as soon as the Welcome arrives. SecureStore reads off the main thread.
        uiScope.launch(Dispatchers.IO) {
            val noSession = SecureStore.loadGroupSession(this@MapActivity) == null
            val pendingJoin = SecureStore.loadPendingJoin(this@MapActivity) != null
            val sharing = SecureStore.loadSharingActive(this@MapActivity)
            // Own account hash + own member id: lets drawPoints keep MY other devices as separate dots.
            val activeSession = SecureStore.loadGroupSession(this@MapActivity)
            val login = SecureStore.loadAccount(this@MapActivity)?.loginName
            ownLoginHash = if (activeSession != null && login != null) {
                io.github.vipemee.hopmap.mls.GroupRepository.memberHash(activeSession.groupId, login)
            } else null
            ownMemberId = activeSession?.memberId
            withContext(Dispatchers.Main) {
                sharingActive = sharing
                // Once per app run only: bouncing on EVERY resume locked the user in the Home
                // screen (no way to reach the map menu, settings or the log export).
                if (noSession && pendingJoin && !bouncedToHomeForJoin) {
                    bouncedToHomeForJoin = true
                    startActivity(Intent(this@MapActivity, HomeActivity::class.java))
                }
                updateShareUi()
            }
        }
        invalidateOptionsMenu()
        // No refreshPositions() here: returning from the menu must not yank the camera
        // back to the current position — the map poll (setting) below keeps data fresh.
        pollJob = uiScope.launch(Dispatchers.IO) {
            var first = true
            while (isActive) {
                // First pass right away (section 7, fix 2): opening the map must not wait a
                // whole poll interval before other members' positions are fetched.
                if (!first) delay(SecureStore.loadMapPollMs(this@MapActivity))
                first = false
                // F6: a group member who looks at the map asks the others for fast updates (renewed
                // about every 4 minutes); F10: the plain-words status of this phone.
                SecureStore.loadGroupSession(this@MapActivity)?.let { s ->
                    if (SecureStore.isGroupSharingEnabled(this@MapActivity, s.groupId)) {
                        runCatching {
                            io.github.vipemee.hopmap.sync.GroupSync.forSession(
                                io.github.vipemee.hopmap.webdav.WebDavClient(),
                                io.github.vipemee.hopmap.mls.MlsEngines.forGroup(s.groupId), s, SecureStore.loadAccount(this@MapActivity),
                            ).requestWatch(this@MapActivity)
                        }
                    }
                }
                updateStatusLine()
                // Network sync and local trace redraw are decoupled: a sync failure must NOT
                // prevent the trace view from showing points recorded locally meanwhile.
                try {
                    val fresh = syncOnce()
                    if (!traceMode && fresh.length() > 0) {
                        withContext(Dispatchers.Main) { if (!traceMode) drawPoints(fresh) }
                    }
                } catch (e: Exception) {
                    LogFile.log(TAG, "poll sync: ${e.message}")
                }
                // Live update of the trace view: a new point recorded by the service cycle
                // (or a manual refresh) is added to the heatmap + timeline from the updated
                // filtered trace, without leaving/re-entering trace mode.
                if (traceMode) {
                    try {
                        redrawTrace()
                    } catch (e: Exception) {
                        LogFile.log(TAG, "poll trace redraw: ${e.message}")
                    }
                }
            }
        }
    }

    /** F10 + F6: the sentence about this phone ("Probably here, still since 02:10; next check in about 15 min") and the watch banner. */
    private suspend fun updateStatusLine() {
        try {
            val now = System.currentTimeMillis()
            val st = io.github.vipemee.hopmap.sync.StatusPublisher.build(this, now)
            val sentence = io.github.vipemee.hopmap.sync.StatusSentence.compose(st, now, own = true, nextCheckMs = SecureStore.loadNextFixDueTs(this))
            val lines = ArrayList<String>()
            lines += renderSentence(sentence)
            val ws = io.github.vipemee.hopmap.sync.WatchMode.state(this)
            if (io.github.vipemee.hopmap.sync.WatchMode.active(this, now)) {
                lines += getString(R.string.watch_banner, (SecureStore.loadWatchFixIntervalMs(this) / 1000).toInt(), formatClock(ws.leaseUntil))
            }
            withContext(Dispatchers.Main) {
                binding.tvStatusLine.text = lines.joinToString("\n")
                binding.tvStatusLine.visibility = if (traceMode) android.view.View.GONE else android.view.View.VISIBLE
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "status line: ${LogFile.brief(e)}")
        }
    }

    private fun formatClock(ms: Long): String =
        java.text.SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date(ms))

    private fun renderSentence(s: io.github.vipemee.hopmap.sync.StatusSentence.Sentence): String {
        val id = resources.getIdentifier(s.key, "string", packageName)
        if (id == 0) return ""
        val args = s.args.map {
            when (it) {
                is io.github.vipemee.hopmap.sync.StatusSentence.Arg.Time -> formatClock(it.ms)
                is io.github.vipemee.hopmap.sync.StatusSentence.Arg.Duration ->
                    if (it.ms >= 60_000L) "${it.ms / 60_000L} min" else "${it.ms / 1000L} s"
                is io.github.vipemee.hopmap.sync.StatusSentence.Arg.Num -> it.n.toInt()
                is io.github.vipemee.hopmap.sync.StatusSentence.Arg.Text -> it.s
            }
        }
        return getString(id, *args.toTypedArray())
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
        if (::mapView.isInitialized) mapView.onPause()
    }

    /**
     * Manual refresh (toolbar button) or on open: first publishes the device's current position
     * (immediate update on the map), then re-syncs all
     * positions and redraws.
     */
    private fun refreshPositions() {
        uiScope.launch(Dispatchers.IO) { SecureStore.logEvent(this@MapActivity, "manual_refresh") }
        // Show the last known position right away: the map zooms immediately
        // without waiting for the fresh GPS fix + the network sync below.
        drawLastKnownOwnPosition()
        updateStatusIcons() // refresh the top icons immediately (location switch etc.)
        uiScope.launch(Dispatchers.IO) {
            try {
                // 1. Current position published right away (offline: queue).
                // A manual refresh ALWAYS requests a fresh fix (never a cached last-known one).
                val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
                val locationOn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && lm.isLocationEnabled
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && !locationOn) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MapActivity, R.string.location_off_msg, Toast.LENGTH_LONG).show()
                        updateStatusIcons()
                    }
                }
                try {
                    // F8: coarse fixes received while waiting are NEVER drawn: the map keeps the
                    // last definitive position ("Refreshing..." in the title bar) and only moves
                    // once, to the accepted fix. Coarse ones go to the RAW trace verbatim.
                    setRefreshing(true)
                    val loc = io.github.vipemee.hopmap.location.LocationProvider.getFreshLocation(this@MapActivity) { prov ->
                        // The coarse provisional fix goes to the RAW trace verbatim.
                        try {
                            SecureStore.saveOwnTracePointRaw(
                                this@MapActivity,
                                io.github.vipemee.hopmap.location.LocationProvider.stampGeoJson(io.github.vipemee.hopmap.location.LocationProvider.buildGeoJson(prov), null, provisional = true),
                                SecureStore.loadUserRetentionDays(this@MapActivity),
                            )
                        } catch (e: Exception) {
                            LogFile.log(TAG, "raw provisional point: ${e.message}")
                        }
                    }
                    val geojson = io.github.vipemee.hopmap.location.LocationProvider.stampGeoJson(
                        io.github.vipemee.hopmap.location.LocationProvider.buildGeoJson(loc),
                        null,
                        movement = SecureStore.loadMovementClass(this@MapActivity),
                        steps = io.github.vipemee.hopmap.location.StepCounter.sampleDelta(this@MapActivity),
                    )
                    // F2 + F8: the shared acceptance rule decides whether this fix may become the
                    // displayed position, a filtered trace point and an upload.
                    val verdict = io.github.vipemee.hopmap.location.PositionGate.check(this@MapActivity, geojson)
                    val retentionDays = SecureStore.loadUserRetentionDays(this@MapActivity)
                    SecureStore.saveOwnTracePointRaw(this@MapActivity, io.github.vipemee.hopmap.location.PositionGate.markRaw(geojson, verdict), retentionDays)
                    val previous = SecureStore.loadOwnLastPosition(this@MapActivity)
                    run fix@{
                    if (!verdict.accepted) {
                        // Gap, not an invented point: keep the old position and say so.
                        val lastTs = previous?.let { formatLocalTs(io.github.vipemee.hopmap.location.PositionPolicy.displayTimestamp(JSONObject(it).optJSONObject("properties"))) }
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@MapActivity,
                                if (lastTs != null) getString(R.string.map_no_precise_position, lastTs) else getString(R.string.map_no_precise_position_none),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        return@fix
                    }
                    val cc = JSONObject(geojson).getJSONObject("geometry").getJSONArray("coordinates")
                    lastOwnLatLng = LatLng(cc.getDouble(1), cc.getDouble(0))
                    // Display policy: keep the previous position as current if it is more
                    // accurate and lies inside the new fix's accuracy circle.
                    // If the previous point is kept (reused), it is stamped with the replaced
                    // (fresh) fix's datetime so the live display and the trace show it.
                    val current = if (verdict == io.github.vipemee.hopmap.location.PositionAcceptance.Verdict.ACCEPT) {
                        io.github.vipemee.hopmap.location.PositionPolicy.displayedCurrent(this@MapActivity, previous, geojson)
                    } else {
                        previous ?: geojson
                    }
                    // A manual refresh also updates the histories (like the background service):
                    // filtered point only if it becomes the current position.
                    if (verdict == io.github.vipemee.hopmap.location.PositionAcceptance.Verdict.ACCEPT) {
                        SecureStore.saveOwnLastPosition(this@MapActivity, current)
                        if (current != previous) {
                            SecureStore.saveOwnTracePoint(this@MapActivity, current, retentionDays)
                        }
                    } else {
                        SecureStore.saveOwnTracePoint(this@MapActivity, geojson, retentionDays)
                    }
                    val session = SecureStore.loadGroupSession(this@MapActivity)
                    val account = SecureStore.loadAccount(this@MapActivity)
                    // Account private folder: every position is recorded there (trace).
                    if (account != null) {
                        val base = dav.findAccountBase(
                            account.server,
                            io.github.vipemee.hopmap.webdav.DavCredentials.Account(account.loginName, account.appPassword),
                        )
                        val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
                        try {
                            solo.publishPosition(this@MapActivity, geojson, currentGeojson = current)
                        } catch (e: Exception) {
                            PositionOutbox.enqueue(this@MapActivity, geojson)
                        }
                    }
                    // Group shared folder: latest position only.
                    if (session != null) {
                        val sync = GroupSync.forSession(dav, MlsEngines.forGroup(session.groupId), session, account)
                        try {
                            sync.publishPosition(this@MapActivity, geojson, currentGeojson = current)
                        } catch (e: Exception) {
                            PositionOutbox.enqueue(this@MapActivity, geojson)
                        }
                    }
                    } // end of run fix@
                } catch (e: Exception) {
                    LogFile.log(TAG, "refresh: current position unavailable: ${e.message}")
                } finally {
                    setRefreshing(false)
                }
                // 2. Full re-sync + redraw. In trace mode, keep the trace view (heatmap +
                // timeline) — never yank the display back to live points; just refresh the trace.
                // The sync may fail (offline): the trace redraw below still runs from the
                // local cache — local storage is the primary store.
                val points = try {
                    syncOnce()
                } catch (e: Exception) {
                    LogFile.log(TAG, "refresh sync: ${e.message}")
                    JSONArray()
                }
                if (traceMode) {
                    redrawTrace()
                }
                withContext(Dispatchers.Main) {
                    if (!traceMode) {
                        drawPoints(points)
                    }
                    updateStatusIcons() // re-check the location switch etc.
                }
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
                // Flushed raw points go to the history only — never overwrite the displayed position.
                PositionOutbox.flush(this@MapActivity) { pending ->
                    sync.publishPosition(this@MapActivity, pending, currentGeojson = SecureStore.loadOwnLastPosition(this@MapActivity) ?: pending)
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "flush outbox: ${e.message}")
            }
            return sync.syncPositions(this@MapActivity, all = true) // map = all positions
        }
        // Local-only mode (no account): the current position comes from the local cache.
        val account = SecureStore.loadAccount(this@MapActivity)
        if (account == null) {
            return SecureStore.loadOwnLastPosition(this@MapActivity)
                ?.let { JSONArray().put(JSONObject(it)) } ?: JSONArray()
        }
        val base = dav.findAccountBase(
            account.server,
            io.github.vipemee.hopmap.webdav.DavCredentials.Account(account.loginName, account.appPassword),
        )
        val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
        try {
            // Flushed raw points go to the history only — never overwrite the displayed position.
            PositionOutbox.flush(this@MapActivity) { pending ->
                solo.publishPosition(this@MapActivity, pending, currentGeojson = SecureStore.loadOwnLastPosition(this@MapActivity) ?: pending)
            }
        } catch (e: Exception) {
            LogFile.log(TAG, "flush outbox solo: ${e.message}")
        }
        val current = solo.readCurrentPosition(this@MapActivity)
            ?: SecureStore.loadOwnLastPosition(this@MapActivity)?.let { JSONObject(it) }
            ?: return JSONArray()
        return JSONArray().put(current)
    }

    // --- Personal trace (account private folder): heatmap + timeline ---

    private var traceMode = false
    /** Cached sharing state (loaded on IO in onCreate) so the UI thread never reads SecureStore. */
    private var sharingActive = false
    private var traceData: io.github.vipemee.hopmap.trace.TraceData = io.github.vipemee.hopmap.trace.TraceData.EMPTY
    private var seekListenerRegistered = false
    private var highlightMarker: Marker? = null
    private var highlightPolygon: Polygon? = null // accuracy circle of the highlighted trace point

    /**
     * F8: a refresh never draws the coarse provisional fixes (they stay in the RAW trace). The
     * map keeps the last definitive position and the title bar says "Refreshing...".
     */
    private fun setRefreshing(on: Boolean) {
        runOnUiThread {
            supportActionBar?.subtitle = if (on) getString(R.string.map_refreshing) else null
        }
    }

    /** Removes all live-display point markers/circles/lines (the lists are cleared too). */
    private fun clearPointLayers() {
        val m = map ?: return
        for (marker in markers) m.removeMarker(marker)
        for (polygon in polygons) m.removePolygon(polygon)
        for (line in lines) m.removePolyline(line)
        markers.clear()
        polygons.clear()
        lines.clear()
        clearHeatmapLayers()
        map?.style?.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>("hop-arcs-src")
            ?.setGeoJson("""{"type":"FeatureCollection","features":[]}""")
    }

    /**
     * Pond trace: dashed arcs bulging north between consecutive points, like the viewer's
     * `hopArc` (quadratic curve, bulge = 0.28 x the hop length), as one dashed line layer.
     */
    private fun drawHopArcs(pts: List<LatLng>) {
        val style = map?.style ?: return
        val coords = org.json.JSONArray()
        for (i in 0 until pts.size - 1) {
            val a = pts[i]; val b = pts[i + 1]
            val k = Math.cos(Math.toRadians((a.latitude + b.latitude) / 2)).let { if (it == 0.0) 1.0 else it }
            val dx = (b.longitude - a.longitude) * k
            val dy = b.latitude - a.latitude
            val len = Math.hypot(dx, dy)
            val arc = org.json.JSONArray()
            if (len == 0.0) {
                arc.put(org.json.JSONArray().put(a.longitude).put(a.latitude))
                arc.put(org.json.JSONArray().put(b.longitude).put(b.latitude))
            } else {
                var px = -dy / len; var py = dx / len
                if (py < 0 || (py == 0.0 && px < 0)) { px = -px; py = -py }
                val h = 0.28 * len
                val cLat = (a.latitude + b.latitude) / 2 + py * h
                val cLon = (a.longitude + b.longitude) / 2 + (px * h) / k
                val n = 16
                for (s in 0..n) {
                    val t = s.toDouble() / n; val u = 1 - t
                    arc.put(org.json.JSONArray()
                        .put(u * u * a.longitude + 2 * u * t * cLon + t * t * b.longitude)
                        .put(u * u * a.latitude + 2 * u * t * cLat + t * t * b.latitude))
                }
            }
            coords.put(arc)
        }
        val geo = org.json.JSONObject().put("type", "Feature").put("properties", org.json.JSONObject())
            .put("geometry", org.json.JSONObject().put("type", "MultiLineString").put("coordinates", coords))
        val src = style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>("hop-arcs-src")
            ?: org.maplibre.android.style.sources.GeoJsonSource("hop-arcs-src").also { style.addSource(it) }
        src.setGeoJson(geo.toString())
        if (style.getLayer("hop-arcs") == null) {
            style.addLayer(
                org.maplibre.android.style.layers.LineLayer("hop-arcs", "hop-arcs-src").withProperties(
                    org.maplibre.android.style.layers.PropertyFactory.lineColor(ContextCompat.getColor(this, R.color.pond_g600)),
                    org.maplibre.android.style.layers.PropertyFactory.lineWidth(3f),
                    org.maplibre.android.style.layers.PropertyFactory.lineDasharray(arrayOf(2f, 2f)),
                    org.maplibre.android.style.layers.PropertyFactory.lineCap(org.maplibre.android.style.layers.Property.LINE_CAP_ROUND),
                )
            )
        }
    }

    /** Toggles between the "live positions" view and the "my trace" view (heatmap + timeline). */
    /** "Live position" button: back to live mode, refresh the data and focus on the current position. */
    private fun showLive() {
        traceMode = false
        binding.llTracePanel.visibility = android.view.View.GONE
        highlightMarker?.let { map?.removeMarker(it) }
        highlightPolygon?.let { map?.removePolygon(it) }
        highlightMarker = null
        highlightPolygon = null
        userMovedCamera = false
        updateFabUi()
        refreshPositions() // updates the data AND focuses on the current position
    }

    /** "My trace" button: switch to trace mode and (re)load the trace. */
    private fun showTrace() {
        if (traceMode) return // already in trace mode
        traceMode = true
        updateFabUi()
        // Show the locally cached trace immediately — local storage is always the primary
        // store (works without any Murena account); then refresh from the network if any.
        // All of it off the main thread: decrypting + parsing the 30-day trace is heavy.
        uiScope.launch(Dispatchers.IO) {
            val bench = io.github.vipemee.hopmap.trace.TraceBench.useBench // F4-1: debug builds only
            val tOpen = System.currentTimeMillis()
            // F4-1: the rows as stored JSON text (no org.json parse of the whole trace).
            val cached = io.github.vipemee.hopmap.trace.TraceData(
                if (bench) io.github.vipemee.hopmap.store.TraceStore.bench(this@MapActivity).loadTraceRows(io.github.vipemee.hopmap.store.TraceStore.KIND_FILTERED)
                else SecureStore.loadOwnTraceRows(this@MapActivity),
            )
            val tLoaded = System.currentTimeMillis()
            if (cached.size > 0) redrawTrace(cached, tOpen, tLoaded)
            if (bench) return@launch // synthetic data: never merged with or uploaded to the account
            val account = SecureStore.loadAccount(this@MapActivity) ?: return@launch // local-only: cache already shown
            try {
                val base = dav.findAccountBase(
                    account.server,
                    io.github.vipemee.hopmap.webdav.DavCredentials.Account(account.loginName, account.appPassword),
                )
                val solo = SoloSync.prepare(this@MapActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@MapActivity))
                // Single account trace (private HopMap/solo/ folder + systematic local cache):
                // identical in solo mode and in group mode (revised ADR 15).
                val trace = solo.readTrace(this@MapActivity, SecureStore.loadUserRetentionDays(this@MapActivity))
                // redrawTrace skips the render if the user switched back to live meanwhile.
                redrawTrace(io.github.vipemee.hopmap.trace.TraceData.of(trace))
                withContext(Dispatchers.Main) {
                    if (!traceMode) return@withContext
                    Toast.makeText(this@MapActivity, getString(R.string.trace_points, trace.length()), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "trace error: ${e.message}")
                withContext(Dispatchers.Main) {
                    // Stay in trace mode (local cache is still displayed); just report the error.
                    Toast.makeText(this@MapActivity, "Trace refresh error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** Highlights the FAB of the current mode (live vs trace): dark bg + white icon when active. */
    private fun updateFabUi() {
        val activeBg = ContextCompat.getColor(this, R.color.ic_launcher_background)
        val inactiveBg = android.graphics.Color.WHITE
        val white = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
        val dark = android.content.res.ColorStateList.valueOf(activeBg)
        binding.fabFocus.backgroundTintList = android.content.res.ColorStateList.valueOf(if (traceMode) inactiveBg else activeBg)
        binding.fabFocus.imageTintList = if (traceMode) dark else white
        binding.fabTrace.backgroundTintList = android.content.res.ColorStateList.valueOf(if (traceMode) activeBg else inactiveBg)
        binding.fabTrace.imageTintList = if (traceMode) white else dark
    }

    /**
     * Online trace + heatmap: time-ordered positions are linked by segments;
     * static positions are filtered out (we only keep the first and last point
     * of each cluster of adjacent points within the accuracy circle, so as not to
     * skew the heatmap at stops). Each segment is colored by the density
     * of overlapping segments (~500 m cells), normalized by the max, on a
     * viridis scale (colorblind-safe).
     */
    /**
     * Loads + parses + geometry on background dispatchers, then renders on main: the trace
     * poll, the refresh and the trace button all go through here (decrypting/parsing a 30-day
     * trace and building thousands of segments on the UI thread caused ANRs).
     */
    private suspend fun redrawTrace(points: io.github.vipemee.hopmap.trace.TraceData? = null, tOpen: Long = 0L, tLoaded: Long = 0L) {
        val pts = points ?: withContext(Dispatchers.IO) { io.github.vipemee.hopmap.trace.TraceData(SecureStore.loadOwnTraceRows(this@MapActivity)) }
        val minWidthM = withContext(Dispatchers.IO) { SecureStore.loadTraceMinWidthM(this@MapActivity) }
        val tGeo0 = System.currentTimeMillis()
        val geom = withContext(Dispatchers.Default) { computeHeatmap(pts, minWidthM) }
        val tGeo1 = System.currentTimeMillis()
        withContext(Dispatchers.Main) {
            if (!traceMode) return@withContext
            traceData = pts
            val tR0 = System.currentTimeMillis()
            renderHeatmap(geom)
            setupTraceTimeline(pts)
            val tR1 = System.currentTimeMillis()
            // F4-1: where the time goes (counts and milliseconds only).
            if (tOpen > 0L) {
                LogFile.log(TAG, "trace screen: points=${pts.size} line=${geom?.lineCount} segments=${geom?.segmentCount} load=${tLoaded - tOpen} ms geometry=${tGeo1 - tGeo0} ms render(main)=${tR1 - tR0} ms total=${tR1 - tOpen} ms")
                // Time until the map has drawn the new sources (first idle after the render).
                val idle = object : org.maplibre.android.maps.MapView.OnDidBecomeIdleListener {
                    override fun onDidBecomeIdle() {
                        mapView.removeOnDidBecomeIdleListener(this)
                        LogFile.log(TAG, "trace screen: map idle after ${System.currentTimeMillis() - tOpen} ms from the tap")
                    }
                }
                mapView.addOnDidBecomeIdleListener(idle)
            }
        }
    }

    private fun renderHeatmap(geom: io.github.vipemee.hopmap.trace.TraceGeometry.Result?) {
        val m = map ?: return
        clearPointLayers()
        highlightMarker?.let { m.removeMarker(it) }
        highlightPolygon?.let { m.removePolygon(it) }
        highlightMarker = null
        highlightPolygon = null
        if (geom == null) return
        val style = m.style ?: return
        // ONE source + ONE layer for all segments (data-driven opacity), instead of one
        // Polyline annotation per segment — the annotation path was O(n) native objects.
        val heat = style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_HEAT)
            ?: org.maplibre.android.style.sources.GeoJsonSource(SRC_TRACE_HEAT).also { style.addSource(it) }
        val link = style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_LINK)
            ?: org.maplibre.android.style.sources.GeoJsonSource(SRC_TRACE_LINK).also { style.addSource(it) }
        val detail = style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_DETAIL)
            ?: org.maplibre.android.style.sources.GeoJsonSource(SRC_TRACE_DETAIL).also { style.addSource(it) }
        // F4-2: the simplified line when zoomed out, every point (the newest ones) from the detail zoom on.
        val detailZoom = SecureStore.loadTraceDetailZoom(this)
        if (style.getLayer(LYR_TRACE_LINK) == null) {
            style.addLayer(
                org.maplibre.android.style.layers.LineLayer(LYR_TRACE_LINK, SRC_TRACE_LINK).withProperties(
                    org.maplibre.android.style.layers.PropertyFactory.lineColor("#2962FF"),
                    org.maplibre.android.style.layers.PropertyFactory.lineOpacity(0.5f),
                    org.maplibre.android.style.layers.PropertyFactory.lineWidth(4f),
                )
            )
        }
        if (style.getLayer(LYR_TRACE_DETAIL) == null) {
            style.addLayer(
                org.maplibre.android.style.layers.LineLayer(LYR_TRACE_DETAIL, SRC_TRACE_DETAIL).withProperties(
                    org.maplibre.android.style.layers.PropertyFactory.lineColor("#2962FF"),
                    org.maplibre.android.style.layers.PropertyFactory.lineOpacity(0.5f),
                    org.maplibre.android.style.layers.PropertyFactory.lineWidth(4f),
                )
            )
        }
        style.getLayerAs<org.maplibre.android.style.layers.LineLayer>(LYR_TRACE_LINK)?.setMaxZoom(detailZoom)
        style.getLayerAs<org.maplibre.android.style.layers.LineLayer>(LYR_TRACE_DETAIL)?.setMinZoom(detailZoom)
        if (style.getLayer(LYR_TRACE_HEAT) == null) {
            style.addLayer(
                org.maplibre.android.style.layers.LineLayer(LYR_TRACE_HEAT, SRC_TRACE_HEAT).withProperties(
                    org.maplibre.android.style.layers.PropertyFactory.lineColor("#2962FF"),
                    org.maplibre.android.style.layers.PropertyFactory.lineOpacity(
                        org.maplibre.android.style.expressions.Expression.get("a")
                    ),
                    org.maplibre.android.style.layers.PropertyFactory.lineWidth(7f),
                )
            )
        }
        heat.setGeoJson(geom.segmentsJson)
        link.setGeoJson(geom.lineJson)
        detail.setGeoJson(geom.detailJson)
        val b = org.maplibre.android.geometry.LatLngBounds.Builder()
            .include(LatLng(geom.cLat - geom.latHalf, geom.cLon - geom.lonHalf))
            .include(LatLng(geom.cLat + geom.latHalf, geom.cLon + geom.lonHalf))
        try {
            m.moveCamera(CameraUpdateFactory.newLatLngBounds(b.build(), 60))
        } catch (e: Exception) {
            m.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(geom.firstLat, geom.firstLon), 13.0))
        }
    }

    /** Empties the trace heatmap sources (live mode / any full redraw). */
    private fun clearHeatmapLayers() {
        val style = map?.style ?: return
        val empty = """{"type":"FeatureCollection","features":[]}"""
        style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_HEAT)?.setGeoJson(empty)
        style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_LINK)?.setGeoJson(empty)
        style.getSourceAs<org.maplibre.android.style.sources.GeoJsonSource>(SRC_TRACE_DETAIL)?.setGeoJson(empty)
    }

    /** Pure geometry (no map, no UI, F4-2): safe on Dispatchers.Default. Null when there is nothing to draw. */
    private fun computeHeatmap(points: io.github.vipemee.hopmap.trace.TraceData, minWidthM: Float): io.github.vipemee.hopmap.trace.TraceGeometry.Result? =
        io.github.vipemee.hopmap.trace.TraceGeometry.compute(
            points,
            io.github.vipemee.hopmap.trace.TraceGeometry.Params(
                toleranceM = SecureStore.loadTraceSimplifyM(this).toDouble(),
                maxPoints = SecureStore.loadTraceMaxPoints(this),
                detailMaxPoints = SecureStore.loadTraceDetailMaxPoints(this),
                minWidthM = minWidthM.toDouble(),
            ),
        )

    /** Timeline: a SeekBar sweeps the trace; the nearest position is highlighted. */
    private fun setupTraceTimeline(points: io.github.vipemee.hopmap.trace.TraceData) {
        // The timeline belongs to trace mode only — never leave it visible in live mode.
        if (!traceMode || points.size == 0) {
            binding.llTracePanel.visibility = android.view.View.GONE
            return
        }
        binding.llTracePanel.visibility = android.view.View.VISIBLE
        binding.seekTrace.max = points.size - 1
        if (!seekListenerRegistered) {
            seekListenerRegistered = true
            binding.seekTrace.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser && progress != seekBar?.progress) return
                    highlightTracePoint(progress)
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })
        }
        binding.seekTrace.progress = points.size - 1
        highlightTracePoint(points.size - 1)
    }

    /**
     * Highlights the trace point at the given index: marker with the datetime (the replaced
     * fix's time when the point was kept) + accuracy value, and its accuracy circle — same
     * information as a live-mode point.
     */
    private fun highlightTracePoint(index: Int) {
        if (index < 0 || index >= traceData.size) return
        val m = map ?: return
        val f = traceData.feature(index) ?: return
        if (f.isNull("geometry")) return // trace event, not a position
        val c = f.getJSONObject("geometry").getJSONArray("coordinates")
        val ll = LatLng(c.getDouble(1), c.getDouble(0))
        val p = f.optJSONObject("properties")
        val icon = motionIcon(p)
        val ts = formatLocalTs(io.github.vipemee.hopmap.location.PositionPolicy.displayTimestamp(p).ifEmpty { "?" })
        val acc = p?.optDouble("accuracy_m", Double.NaN)?.takeIf { !it.isNaN() && it > 0 }
        val accLabel = if (acc != null) String.format(Locale.US, "±%.0f m", acc) else null
        highlightMarker?.let { m.removeMarker(it) }
        highlightPolygon?.let { m.removePolygon(it) }
        highlightMarker = m.addMarker(
            MarkerOptions()
                .position(ll)
                .title(icon + getString(R.string.trace_time_at, ts))
                .snippet(accLabel ?: "")
        )
        if (acc != null) {
            highlightPolygon = m.addPolygon(
                PolygonOptions()
                    .addAll(circlePoints(ll, acc))
                    .fillColor(0x2633AAFF)
                    .strokeColor(0x9933AAFF.toInt())
            )
        }
        // F5-2: say that the phone stayed here, and why a gap came before this point, instead of a hole.
        val stay = io.github.vipemee.hopmap.trace.TraceNotes.stay(p, SecureStore.loadTraceStayMinMs(this))
        val reason = io.github.vipemee.hopmap.trace.TraceNotes.gapReason(p)?.let { code ->
            val id = resources.getIdentifier(io.github.vipemee.hopmap.trace.TraceNotes.gapReasonKey(code), "string", packageName)
            if (id != 0) getString(R.string.trace_gap_reason, getString(id)) else null
        }
        val head = if (accLabel != null) "$icon$ts  $accLabel" else "$icon$ts"
        binding.tvTraceTime.text = listOfNotNull(
            head,
            stay?.let { getString(R.string.trace_stay, formatLocalTs(p?.optString("timestamp", "") ?: ""), formatLocalTs(p?.optString("replaced_timestamp", "") ?: "")) },
            reason,
        ).joinToString("\n")
    }

    /**
     * Motion-type icon for a point, shown next to the datetime when it is clicked:
     * from the point's own "movement" property (stamped at acquisition); for older
     * points or other members' points without it, derived from speed_mps with the
     * same thresholds as the movement state machine. Empty when undeterminable.
     */
    private fun motionIcon(p: JSONObject?): String {
        if (p == null) return ""
        val fromLabel = p.optString("movement", "")
        val state = when (fromLabel) {
            "vehicle" -> io.github.vipemee.hopmap.location.MovementState.VEHICLE
            "walking" -> io.github.vipemee.hopmap.location.MovementState.WALKING
            "stopped" -> io.github.vipemee.hopmap.location.MovementState.STOPPED
            else -> {
                val speed = p.optDouble("speed_mps", Double.NaN)
                if (speed.isNaN() || speed < 0) return ""
                when {
                    speed >= SecureStore.loadVehicleSpeedMps(this) -> io.github.vipemee.hopmap.location.MovementState.VEHICLE
                    speed >= SecureStore.loadWalkingSpeedMps(this) -> io.github.vipemee.hopmap.location.MovementState.WALKING
                    else -> io.github.vipemee.hopmap.location.MovementState.STOPPED
                }
            }
        }
        return when (state) {
            io.github.vipemee.hopmap.location.MovementState.VEHICLE -> "🚗 "
            io.github.vipemee.hopmap.location.MovementState.WALKING -> "🚶 "
            io.github.vipemee.hopmap.location.MovementState.STOPPED -> "🧍 "
        }
    }

    /** Human-readable age of a point ("5 min ago") from its displayed-datetime epoch ms; null when unknown. */
    private fun lastSeenLabel(tsMs: Long): String? {
        if (tsMs <= 0) return null
        val ageS = ((System.currentTimeMillis() - tsMs) / 1000).coerceAtLeast(0)
        return when {
            ageS < 60 -> getString(R.string.last_seen_seconds_ago, ageS)
            ageS < 3600 -> getString(R.string.last_seen_min_ago, ageS / 60)
            ageS < 86400 -> getString(R.string.last_seen_hour_ago, ageS / 3600)
            else -> getString(R.string.last_seen_day_ago, ageS / 86400)
        }
    }

    /**
     * Local display: timestamps are stored in UTC (ISO-8601 'Z') and shown
     * in the device's time zone (local delta).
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

    @Volatile private var ownLoginHash: String? = null
    @Volatile private var ownMemberId: String? = null

    private fun drawPoints(points: JSONArray) {
        lastPoints = points
        val m = map ?: return
        clearPointLayers()

        val all = mutableListOf<LatLng>()
        try {
            // One dot per user: several devices of the same account publish with different
            // memberIds but the same _login_hash — keep only the most recent point per hash.
            // EXCEPT for MY OWN account: my other device is shown as its own dot (this device
            // is "self"), otherwise two phones of one account could never be told apart.
            val newestByUser = linkedMapOf<String, Int>()
            for (i in 0 until points.length()) {
                val f = points.optJSONObject(i) ?: continue
                val p = f.optJSONObject("properties")
                val hash = p?.optString("_login_hash", "")?.ifEmpty { null }
                val sender = p?.optString("_sender", "")?.ifEmpty { null }
                val key = when {
                    hash == null -> "pt:$i"
                    hash == ownLoginHash -> "own:" + (if (sender == null || sender.equals(ownMemberId, ignoreCase = true)) "self" else sender)
                    else -> hash
                }
                val ts = io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(f.toString())
                val prev = newestByUser[key]
                if (prev == null || ts >= io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(points.optJSONObject(prev).toString())) {
                    newestByUser[key] = i
                }
            }
            // Stable animal per device (persisted): this phone = 0, then first free style.
            val gid = SecureStore.loadGroupSession(this)?.groupId ?: ""
            val styles = SecureStore.loadMemberStyles(this, gid).toMutableMap()
            var stylesChanged = false
            deviceRows.clear()
            hiddenDevices = SecureStore.loadHiddenDevices(this, gid)
            val density = resources.displayMetrics.density
            for ((userKey, i) in newestByUser.entries.sortedBy { it.value }) {
                val styleKey = if (userKey.startsWith("pt:")) "pt" else userKey
                var styleIdx = styles[styleKey]
                if (styleIdx == null) {
                    styleIdx = if (styleKey == "own:self") 0
                    else (0 until AnimalStyles.STYLES.size).firstOrNull { it !in styles.values } ?: (styles.size % AnimalStyles.STYLES.size)
                    styles[styleKey] = styleIdx
                    stylesChanged = true
                }
                val f = points.getJSONObject(i)
                val c = f.getJSONObject("geometry").getJSONArray("coordinates")
                val ll = LatLng(c.getDouble(1), c.getDouble(0))
                deviceRows.add(
                    DeviceRow(
                        styleKey, styleIdx, ll,
                        io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(f.toString()),
                        when {
                            styleKey == "own:self" -> getString(R.string.phones_this_phone)
                            styleKey.startsWith("own:") -> getString(R.string.phones_my_other_phone)
                            else -> getString(R.string.phones_member, styleKey.take(4))
                        },
                    )
                )
                if (styleKey in hiddenDevices) continue
                all.add(ll)

                val p = f.optJSONObject("properties")
                // Kept (reused) points show the replaced fix's datetime instead of their own.
                // The motion-type icon identifies how the device was moving at that point.
                val isOtherOwnDevice = p != null && ownLoginHash != null &&
                    p.optString("_login_hash") == ownLoginHash &&
                    p.optString("_sender", "").let { it.isNotEmpty() && !it.equals(ownMemberId, ignoreCase = true) }
                val title = (if (isOtherOwnDevice) getString(R.string.map_other_device) else "") + motionIcon(p) + formatLocalTs(io.github.vipemee.hopmap.location.PositionPolicy.displayTimestamp(p).ifEmpty { "?" })
                val snippet = StringBuilder()
                if (p != null) {
                    val acc = p.optDouble("accuracy_m", Double.NaN)
                    if (!acc.isNaN()) {
                        snippet.append(String.format(Locale.US, "±%.0f m", acc))
                    }
                    if (p.has("provider")) {
                        snippet.append(" (").append(p.optString("provider")).append(")")
                    }
                    // "Last seen" age from the point's displayed datetime: a stale point
                    // (offline, no GPS) is distinguishable from a live one.
                    lastSeenLabel(io.github.vipemee.hopmap.location.PositionPolicy.timestampMs(f.toString()))
                        ?.let { snippet.append(" · ").append(it) }
                    // A2-6: a heartbeat says "phone alive" — show when the position was really measured.
                    p.optString(io.github.vipemee.hopmap.location.PositionPolicy.PROP_LAST_FIX_TS, "").takeIf { it.isNotEmpty() }
                        ?.let { snippet.append(" · ").append(getString(R.string.map_last_fix, formatLocalTs(it))) }
                }
                val icon = org.maplibre.android.annotations.IconFactory.getInstance(this)
                    .fromBitmap(AnimalStyles.bitmap(styleIdx, density * 1.4f))
                markers.add(m.addMarker(MarkerOptions().position(ll).title(AnimalStyles.style(styleIdx).name + " · " + title).snippet(snippet.toString()).icon(icon)))

                // Heading arrow: when the fix carries a bearing, a small triangle is drawn
                // under the pin, pointing in the direction of movement.
                if (p != null && p.has("bearing_deg")) {
                    val b = p.optDouble("bearing_deg", Double.NaN)
                    if (!b.isNaN() && b >= 0) {
                        polygons.add(
                            m.addPolygon(
                                PolygonOptions()
                                    .addAll(arrowPoints(ll, b, 40.0))
                                    .fillColor(0xCC33AAFF.toInt())
                                    .strokeColor(0xFF33AAFF.toInt())
                            )
                        )
                    }
                }

                // Certainty circle (accuracy in meters): always shown, even for a
                // poor accuracy (e.g. network fix several km away).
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
            if (stylesChanged) SecureStore.saveMemberStyles(this, gid, styles)
        } catch (e: Exception) {
            LogFile.log(TAG, "point display error: ${e.message}")
        }

        // Trace mode: polyline + zoom on the WHOLE trace with margin — unless the user
        // panned/zoomed manually. If all points are very close, the zoom is capped to keep
        // at least ~300 m of visible width (otherwise the map would be unreadable).
        if (traceMode && all.isNotEmpty()) {
            if (all.size > 1) {
                drawHopArcs(all)
            }
            val minLat = all.minOf { it.latitude }
            val maxLat = all.maxOf { it.latitude }
            val minLon = all.minOf { it.longitude }
            val maxLon = all.maxOf { it.longitude }
            val cLat = (minLat + maxLat) / 2
            val cLon = (minLon + maxLon) / 2
            val minSpanDeg = SecureStore.loadTraceMinWidthM(this).toDouble() / 111320.0
            val latHalf = maxOf((maxLat - minLat) / 2, minSpanDeg / 2)
            val lonHalf = maxOf((maxLon - minLon) / 2, minSpanDeg / 2 / Math.cos(Math.toRadians(cLat)).coerceAtLeast(0.01))
            val b = org.maplibre.android.geometry.LatLngBounds.Builder()
                .include(org.maplibre.android.geometry.LatLng(cLat - latHalf, cLon - lonHalf))
                .include(org.maplibre.android.geometry.LatLng(cLat + latHalf, cLon + lonHalf))
            try {
                m.moveCamera(CameraUpdateFactory.newLatLngBounds(b.build(), 80))
            } catch (e: Exception) {
                m.moveCamera(CameraUpdateFactory.newLatLngZoom(all.last(), 13.0))
            }
        } else if (!traceMode && !userMovedCamera) {
            // Auto-follow: on each new position, recenter — unless the user
            // panned/zoomed the map manually (the focus button re-enables follow).
            val target = lastOwnLatLng ?: all.firstOrNull()
            if (target != null) {
                m.moveCamera(CameraUpdateFactory.newLatLngZoom(target, 15.0))
            }
        }
        // A4-12: an empty state on the map, not a Toast popping up at every refresh.
        binding.tvEmpty.visibility = if (all.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE
    }

    /** Circle of radius radiusM around center, rendered as a polygon (48 vertices + closed ring). */
    /**
     * Small triangle centered on [center], pointing in direction [bearingDeg] (0 = north,
     * clockwise), [sizeM] meters long — the heading arrow under a pin.
     */
    private fun arrowPoints(center: LatLng, bearingDeg: Double, sizeM: Double): List<LatLng> {
        val lat0 = Math.toRadians(center.latitude)
        val lon0 = Math.toRadians(center.longitude)
        fun dest(bearingDeg: Double, distM: Double): LatLng {
            val brng = Math.toRadians(bearingDeg)
            val dr = distM / 6371000.0
            val lat = Math.asin(Math.sin(lat0) * Math.cos(dr) + Math.cos(lat0) * Math.sin(dr) * Math.cos(brng))
            val lon = lon0 + Math.atan2(
                Math.sin(brng) * Math.sin(dr) * Math.cos(lat0),
                Math.cos(dr) - Math.sin(lat0) * Math.sin(lat),
            )
            return LatLng(Math.toDegrees(lat), Math.toDegrees(lon))
        }
        // Tip ahead in the bearing direction, two base corners behind ±90°.
        return listOf(
            dest(bearingDeg, sizeM),
            dest(bearingDeg + 150, sizeM * 0.5),
            dest(bearingDeg - 150, sizeM * 0.5),
        )
    }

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

    private fun initMap() {
        mapView.getMapAsync { m ->
            map = m
            // A manual pan (finger) or zoom cuts auto-follow.
            m.addOnCameraMoveStartedListener { reason ->
                if (reason == org.maplibre.android.maps.MapLibreMap.OnCameraMoveStartedListener.REASON_API_GESTURE) {
                    userMovedCamera = true
                }
            }
            // Reading the style from the APK zip on the main thread caused StrictMode
            // DiskReadViolations (ZipFile) and contributed to ANRs — load it on IO.
            uiScope.launch(Dispatchers.IO) {
                val styleJson = try {
                    loadAsset("osm-style.json")
                } catch (e: Exception) {
                    LogFile.log(TAG, "unreadable style: ${e.message}")
                    null
                }
                if (styleJson != null) {
                    withContext(Dispatchers.Main) {
                        m.setStyle(Style.Builder().fromJson(styleJson)) { refreshPositions() }
                    }
                }
            }
        }
    }

    private fun loadAsset(name: String): String {
        assets.open(name).use { input ->
            return String(input.readBytes(), Charsets.UTF_8)
        }
    }

    override fun onStart() {
        super.onStart()
        if (::mapView.isInitialized) mapView.onStart()
    }

    override fun onStop() {
        super.onStop()
        if (::mapView.isInitialized) mapView.onStop()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::mapView.isInitialized) mapView.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::mapView.isInitialized) mapView.onSaveInstanceState(outState)
    }
}
