package io.github.vipemee.hopmap.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.MenuItem
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import io.github.vipemee.hopmap.pairing.Pairing
import io.github.vipemee.hopmap.R
import org.json.JSONArray
import org.json.JSONObject
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.databinding.ActivitySettingsBinding
import io.github.vipemee.hopmap.mls.GroupConfig
import io.github.vipemee.hopmap.mls.GroupRepository
import io.github.vipemee.hopmap.mls.GroupRole
import io.github.vipemee.hopmap.mls.MlsEngineUnavailableException
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.sync.GroupSync
import io.github.vipemee.hopmap.sync.SoloSync
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * App settings.
 *
 * - "General" section (all): position history depth kept on the server
 *   (applied to the active group session and used as the default when creating a group),
 *   and clearing the local session.
 * - "Group administration" section (admin only): copy the invite link,
 *   process join requests (KeyPackages -> Welcome/Commit MLS), view members,
 *   exclude a member (MLS rekey + deletion of their files).
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "SettingsActivity"
    }

    private lateinit var binding: ActivitySettingsBinding
    private val dav = WebDavClient()
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    /** A4-10: leaving the screen commits the field being edited (its focus listener saves it). */
    override fun onPause() {
        currentFocus?.clearFocus()
        super.onPause()
    }

    private fun confirmResetAdvanced() {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.set_advanced_reset)
            .setMessage(R.string.set_advanced_reset_msg)
            .setPositiveButton(R.string.set_advanced_reset) { _, _ ->
                SecureStore.resetAdvancedSettings(this)
                recreate() // fields show the defaults again
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.settings_title)
        handlePairingDeepLink(intent)

        // --- General: history depth ---
        val labels = resources.getStringArray(R.array.retention_labels)
        val values = resources.getIntArray(R.array.retention_values)
        binding.spinnerRetention.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            labels,
        )
        val current = SecureStore.loadUserRetentionDays(this)
        binding.spinnerRetention.setSelection(values.indexOf(current).coerceAtLeast(0))
        binding.spinnerRetention.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                private var first = true
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: android.view.View?,
                    position: Int,
                    id: Long,
                ) {
                    if (first) { // don't re-apply the initial value on load
                        first = false
                        return
                    }
                    val days = values[position]
                    SecureStore.saveUserRetentionDays(this@SettingsActivity, days)
                    applyRetentionToSession(days)
                    binding.tvStatus.text = getString(R.string.history_depth) + " : " + labels[position]
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }

        // --- Position frequency per condition (AdaptiveInterval presets) ---
        val presetLabels = resources.getStringArray(R.array.interval_preset_labels)
        fun setupFreqSpinner(spinner: android.widget.Spinner, currentIdx: Int, onPick: (Int) -> Unit) {
            spinner.adapter = android.widget.ArrayAdapter(
                this, android.R.layout.simple_spinner_dropdown_item, presetLabels,
            )
            spinner.setSelection(currentIdx.coerceIn(presetLabels.indices))
            spinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
                private var first = true
                override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                    if (first) { first = false; return }
                    onPick(position)
                }
                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
            }
        }
        val ranges = SecureStore.loadIntervalPresets(this)
        setupFreqSpinner(binding.spinnerFreqVehicle, ranges.vehicleIdx) { savePresets(it, ranges.walkingIdx, ranges.stoppedIdx) }
        setupFreqSpinner(binding.spinnerFreqWalking, ranges.walkingIdx) { savePresets(ranges.vehicleIdx, it, ranges.stoppedIdx) }
        setupFreqSpinner(binding.spinnerFreqStopped, ranges.stoppedIdx) { savePresets(ranges.vehicleIdx, ranges.walkingIdx, it) }
        // Stopped-motion heartbeat: shared position datetime refresh WITHOUT a GPS fix
        // (separate interval, can be much shorter than the stopped GPS fix interval).
        setupFreqSpinner(binding.spinnerFreqHeartbeat, SecureStore.loadStoppedHeartbeatIdx(this)) {
            SecureStore.saveStoppedHeartbeatIdx(this, it)
        }

        // --- Location & map reference values (AGENTS.md rule: settings, never constants) ---
        setupLocationSettings()

        // --- Danger zone: delete the whole trace (local cache + Murena backup) ---
        binding.btnDeleteTrace.setOnClickListener { confirmDeleteTrace() }

        // --- Diagnostic backup export (share sheet: LocalSend, mail, …) ---
        binding.btnExportBackup.setOnClickListener { exportBackupWithConsent() }

        // --- Desktop pairing (v2, docs/PAIRING-V2.md): QR from the in-app scanner + code check ---
        binding.btnPairDesktop.setOnClickListener {
            if (Pairing.isPaired(this)) confirmUnpair() else scanPairingQr()
        }
        refreshPairingButton()
    }

    private fun refreshPairingButton() {
        binding.btnPairDesktop.setText(
            if (Pairing.isPaired(this)) R.string.unpair_desktop else R.string.pair_desktop,
        )
    }

    /** In-app scanner: the ONLY way a pairing QR is accepted (A1-2). */
    private fun scanPairingQr() {
        com.google.zxing.integration.android.IntentIntegrator(this)
            .setDesiredBarcodeFormats(com.google.zxing.integration.android.IntentIntegrator.QR_CODE)
            .setPrompt(getString(R.string.pair_desktop_scan_prompt))
            .setBeepEnabled(false)
            .initiateScan()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        val result = com.google.zxing.integration.android.IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (result != null) {
            // Never log QR contents: the v2 QR carries the pairing secret (A1-10).
            result.contents?.let { onPairingQrScanned(it) }
            return
        }
        super.onActivityResult(requestCode, resultCode, data)
    }

    /** Scanned QR: parse it, then ask the user to confirm they started the pairing themselves. */
    private fun onPairingQrScanned(raw: String) {
        LogFile.log("SettingsActivity", "pairing QR scanned")
        try {
            Pairing.parseQr(raw)
        } catch (e: IllegalArgumentException) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.pair_desktop_title)
            .setMessage(R.string.pair_confirm_msg)
            .setPositiveButton(R.string.pair_confirm_ok) { _, _ -> startPairing(raw) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Step 1 on IO: answer the viewer, then show the code to compare. */
    private fun startPairing(raw: String) {
        uiScope.launch(Dispatchers.IO) {
            val pending = try {
                Pairing.start(this@SettingsActivity, raw)
            } catch (e: Exception) {
                LogFile.log("SettingsActivity", "pairing failed: ${e.message}")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@SettingsActivity, getString(R.string.pair_failed, e.message), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            withContext(Dispatchers.Main) { showSasDialog(pending) }
        }
    }

    /** Step 2: the user compares the code on both screens; only "Matches" publishes anything. */
    private fun showSasDialog(pending: Pairing.Pending) {
        if (isFinishing || isDestroyed) {
            uiScope.launch(Dispatchers.IO + NonCancellable) { Pairing.abort(applicationContext, pending) }
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.pair_sas_title)
            .setMessage(getString(R.string.pair_sas_msg, pending.sas))
            .setCancelable(false)
            .setPositiveButton(R.string.pair_sas_match) { _, _ ->
                uiScope.launch(Dispatchers.IO + NonCancellable) {
                    val ok = runCatching { Pairing.confirm(applicationContext, pending) }
                        .onFailure { LogFile.log("SettingsActivity", "pairing seal failed: ${it.message}") }
                    withContext(Dispatchers.Main) {
                        refreshPairingButton()
                        Toast.makeText(
                            this@SettingsActivity,
                            if (ok.isSuccess) getString(R.string.pair_done) else getString(R.string.pair_failed, ok.exceptionOrNull()?.message),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .setNegativeButton(R.string.pair_sas_mismatch) { _, _ ->
                uiScope.launch(Dispatchers.IO + NonCancellable) { Pairing.abort(applicationContext, pending) }
                Toast.makeText(this, R.string.pair_aborted, Toast.LENGTH_LONG).show()
            }
            .show()
    }

    private fun confirmUnpair() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.unpair_desktop)
            .setMessage(R.string.unpair_confirm_msg)
            .setPositiveButton(R.string.unpair_confirm_ok) { _, _ ->
                uiScope.launch(Dispatchers.IO + NonCancellable) {
                    val ok = runCatching { Pairing.unpair(applicationContext) }
                        .onFailure { LogFile.log("SettingsActivity", "unpair failed: ${it.message}") }
                    withContext(Dispatchers.Main) {
                        refreshPairingButton()
                        Toast.makeText(
                            this@SettingsActivity,
                            if (ok.isSuccess) R.string.unpair_done else R.string.unpair_failed,
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingDeepLink(intent)
    }

    /**
     * hopmap-pair: link opened from another app or a web page (anyone can fire one): it NEVER
     * pairs. It explains that pairing goes through the in-app scanner and offers to open it.
     */
    private fun handlePairingDeepLink(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        if (!Pairing.isPairingUri(uri.toString())) return
        intent.data = null
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.pair_desktop_title)
            .setMessage(R.string.pair_deeplink_msg)
            .setPositiveButton(R.string.pair_desktop_scan_qr) { _, _ -> scanPairingQr() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * Consent dialog: one checkbox per data category (trace OFF by default), then the
     * selected categories are exported and shared via the system share sheet.
     */
    private fun exportBackupWithConsent() {
        val categories = listOf(
            R.string.export_cat_device to "device",
            R.string.export_cat_sensors to "sensors",
            R.string.export_cat_settings to "settings",
            R.string.export_cat_events to "events",
            R.string.export_cat_log to "log",
            R.string.export_cat_trace to "trace",
            R.string.export_cat_trace_raw to "trace_raw",
        )
        val boxes = mutableListOf<android.widget.CheckBox>()
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        for ((labelRes, key) in categories) {
            val cb = android.widget.CheckBox(this).apply {
                // F4-5: the estimate is filled in once the counts are known (see below).
                text = if (key.startsWith("trace")) getString(labelRes, "...") else getString(labelRes)
                isChecked = !key.startsWith("trace") // trace is opt-in (privacy); the raw trace even more so
                tag = key
            }
            boxes.add(cb)
            layout.addView(cb)
        }
        // F4-5: size estimates from the row counts and a small sample (no full load).
        uiScope.launch(Dispatchers.IO) {
            val est = io.github.vipemee.hopmap.trace.TraceExportEstimate.estimate(this@SettingsActivity)
            withContext(Dispatchers.Main) {
                for (cb in boxes) {
                    when (cb.tag) {
                        "trace" -> cb.text = getString(R.string.export_cat_trace, est.filteredLabel)
                        "trace_raw" -> cb.text = getString(R.string.export_cat_trace_raw, est.rawLabel)
                    }
                }
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.export_backup_title)
            .setMessage(R.string.export_backup_consent)
            .setView(layout)
            .setPositiveButton(R.string.export_backup_share) { _, _ ->
                val selected = boxes.filter { it.isChecked }.map { it.tag as String }.toSet()
                // 2 MB log + traces + toString(2): built and written on IO, never on the UI thread.
                binding.tvStatus.text = getString(R.string.export_backup_in_progress)
                uiScope.launch(Dispatchers.IO) {
                    val file = try {
                        writeBackupFile(buildDiagnosticReport(selected), selected)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "backup build error: ${e.message}")
                        null
                    }
                    withContext(Dispatchers.Main) {
                        if (file != null) shareBackup(file)
                        else Toast.makeText(this@SettingsActivity, R.string.export_backup_failed, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun buildDiagnosticReport(selected: Set<String>): JSONObject {
        val pm = packageManager
        val pi = try { pm.getPackageInfo(packageName, 0) } catch (e: Exception) { null }
        val versionName = pi?.versionName ?: "?"
        val versionCode = pi?.longVersionCode ?: 0L

        // Device + performance
        val am = getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mem = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val device = JSONObject().apply {
            put("manufacturer", android.os.Build.MANUFACTURER)
            put("model", android.os.Build.MODEL)
            put("device", android.os.Build.DEVICE)
            put("android", android.os.Build.VERSION.RELEASE)
            put("sdkInt", android.os.Build.VERSION.SDK_INT)
            put("abi", android.os.Build.SUPPORTED_ABIS.joinToString(","))
            put("cores", Runtime.getRuntime().availableProcessors())
            put("totalRamMb", mem.totalMem / (1024 * 1024))
        }

        // Sensors (count + names, capped) + location providers
        val sm = getSystemService(android.content.Context.SENSOR_SERVICE) as android.hardware.SensorManager
        val sensors = sm.getSensorList(android.hardware.Sensor.TYPE_ALL)
        val sensorInfo = JSONObject().apply {
            put("count", sensors.size)
            put("names", JSONArray(sensors.take(60).map { it.name }))
        }
        val lm = getSystemService(android.content.Context.LOCATION_SERVICE) as android.location.LocationManager
        val providers = JSONArray(lm.getProviders(true).map { p ->
            JSONObject().apply {
                put("name", p)
                put("enabled", lm.isProviderEnabled(p))
            }
        })

        // App settings + state
        val ranges = SecureStore.loadIntervalPresets(this)
        val presetLabels = resources.getStringArray(R.array.interval_preset_labels)
        val settings = JSONObject().apply {
            put("retentionDays", SecureStore.loadUserRetentionDays(this@SettingsActivity))
            put("intervalVehicle", presetLabels[ranges.vehicleIdx.coerceIn(presetLabels.indices)])
            put("intervalWalking", presetLabels[ranges.walkingIdx.coerceIn(presetLabels.indices)])
            put("intervalStopped", presetLabels[ranges.stoppedIdx.coerceIn(presetLabels.indices)])
            put("locationTimeoutS", SecureStore.loadLocationTimeoutS(this@SettingsActivity))
            put("locationMaxWaitMs", SecureStore.loadLocationMaxWaitMs(this@SettingsActivity))
            put("goodAccuracyM", SecureStore.loadGoodAccuracyM(this@SettingsActivity))
            put("fusedIntervalMs", SecureStore.loadFusedIntervalMs(this@SettingsActivity))
            put("fusedMinIntervalMs", SecureStore.loadFusedMinIntervalMs(this@SettingsActivity))
            put("maxAccuracyM", SecureStore.loadMaxAccuracyM(this@SettingsActivity))
            put("maxSpeedMps", SecureStore.loadMaxSpeedMps(this@SettingsActivity))
            put("stationaryMarginM", SecureStore.loadStationaryMarginM(this@SettingsActivity))
            put("vehicleSpeedMps", SecureStore.loadVehicleSpeedMps(this@SettingsActivity))
            put("walkingSpeedMps", SecureStore.loadWalkingSpeedMps(this@SettingsActivity))
            put("stillThresholdMps2", SecureStore.loadStillThresholdMps2(this@SettingsActivity))
            put("stillAfterMs", SecureStore.loadStillAfterMs(this@SettingsActivity))
            put("speedMaxAgeMs", SecureStore.loadSpeedMaxAgeMs(this@SettingsActivity))
            put("movementUpgradeConfirmMs", SecureStore.loadMovementUpgradeConfirmMs(this@SettingsActivity))
            put("movementDowngradeAfterMs", SecureStore.loadMovementDowngradeAfterMs(this@SettingsActivity))
            put("movementState", SecureStore.loadMovementClass(this@SettingsActivity))
            put("mapPollMs", SecureStore.loadMapPollMs(this@SettingsActivity))
            put("traceMinWidthM", SecureStore.loadTraceMinWidthM(this@SettingsActivity))
            put("murenaHttpTimeoutMs", SecureStore.loadMurenaHttpTimeoutMs(this@SettingsActivity))
            put("davHttpTimeoutMs", SecureStore.loadDavHttpTimeoutMs(this@SettingsActivity))
            put("loginPollIntervalMs", SecureStore.loadLoginPollIntervalMs(this@SettingsActivity))
            put("loginPollMaxAttempts", SecureStore.loadLoginPollMaxAttempts(this@SettingsActivity))
            put("recordingActive", SecureStore.loadSharingActive(this@SettingsActivity))
            put("hasMurenaAccount", SecureStore.loadAccount(this@SettingsActivity) != null)
            put("hasGroup", SecureStore.loadGroupSession(this@SettingsActivity) != null)
        }

        // Diagnostic log: the last N LINES (F1-2), each capped; not the last N characters.
        val logText = try {
            io.github.vipemee.hopmap.util.LogFile.exportTail(
                this@SettingsActivity,
                SecureStore.loadExportLogLines(this@SettingsActivity),
                SecureStore.loadLogLineMaxChars(this@SettingsActivity),
            )
        } catch (e: Exception) {
            ""
        }

        return JSONObject().apply {
            put("app", JSONObject().put("name", "HopMap").put("version", versionName).put("versionCode", versionCode))
            put("exportedAt", GroupRepository.isoNow())
            if ("device" in selected) put("device", device)
            if ("sensors" in selected) {
                put("sensors", sensorInfo)
                put("locationProviders", providers)
            }
            if ("settings" in selected) put("settings", settings)
            if ("events" in selected) put("events", SecureStore.loadEvents(this@SettingsActivity)) // recording on/off, manual refreshes, with timestamps
            if ("log" in selected) {
                put("diagnosticLog", logText)
                // F1-3: counters of the current (not yet logged) hour; earlier hours are log lines.
                put("usageCountersCurrentHour", io.github.vipemee.hopmap.util.UsageStats.global.snapshotJson())
            }
            // F4-5: the traces are NOT part of this object: they are streamed compactly by writeBackupFile.
            put("traceFormat", JSONObject()
                .put("filteredSimplified", "trace" in selected && SecureStore.loadExportSimplifyM(this@SettingsActivity) > 0f)
                .put("simplifyToleranceM", SecureStore.loadExportSimplifyM(this@SettingsActivity).toDouble())
                .put("coordinateDecimals", 6)
                .put("rawIncluded", "trace_raw" in selected))
        }
    }

    /** Writes the report to the cache and opens the system share sheet (LocalSend, mail, …). */
    private fun writeBackupFile(report: JSONObject, selected: Set<String>): java.io.File {
        val dir = java.io.File(cacheDir, "exports").apply { mkdirs() }
        val file = java.io.File(dir, "hopmap-backup-${System.currentTimeMillis()}.json")
        // F4-5: filtered trace simplified by default, raw trace only when asked, compact features, same keys.
        val arrays = ArrayList<Pair<String, List<JSONObject>>>()
        if ("trace" in selected) {
            val all = SecureStore.loadOwnTrace(this)
            val list = (0 until all.length()).mapNotNull { all.optJSONObject(it) }
            arrays.add("traceFiltered" to io.github.vipemee.hopmap.trace.TraceExport.thinFiltered(
                list, SecureStore.loadExportSimplifyM(this).toDouble(), SecureStore.loadExportKeepGapMs(this),
            ))
        }
        if ("trace_raw" in selected) {
            val all = SecureStore.loadOwnTraceRaw(this)
            arrays.add("traceRaw" to (0 until all.length()).mapNotNull { all.optJSONObject(it) })
        }
        file.bufferedWriter(Charsets.UTF_8).use { io.github.vipemee.hopmap.trace.TraceExport.writeReport(it, report, arrays) }
        return file
    }

    private fun shareBackup(f: java.io.File) {
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "io.github.vipemee.hopmap.fileprovider", f)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.export_backup)))
            binding.tvStatus.text = getString(R.string.export_backup_done, f.name)
        } catch (e: Exception) {
            LogFile.log(TAG, "shareBackup error: ${e.message}")
            Toast.makeText(this, "Export failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Confirmation dialog, then deletion of the local trace and of HopMap/solo/ on Murena. */
    private fun confirmDeleteTrace() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.delete_all_trace)
            .setMessage(R.string.delete_all_trace_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                binding.btnDeleteTrace.isEnabled = false
                // Activity scope, but the deletion itself must not be cut halfway if the user
                // leaves the screen: NonCancellable; the UI update is skipped once destroyed.
                uiScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    var serverNote = ""
                    try {
                        val account = SecureStore.loadAccount(this@SettingsActivity)
                        if (account != null) {
                            val dav = io.github.vipemee.hopmap.webdav.WebDavClient()
                            val base = dav.findAccountBase(
                                account.server,
                                io.github.vipemee.hopmap.webdav.DavCredentials.Account(account.loginName, account.appPassword),
                            )
                            SoloSync.prepare(
                                this@SettingsActivity, dav, account, base,
                                SecureStore.getOrCreateMemberId(this@SettingsActivity),
                            ).deleteAllServerSide()
                            serverNote = " (+ Murena backup)"
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "deleteAllServerSide error: ${e.message}")
                        serverNote = " (Murena backup deletion failed: ${e.message})"
                    }
                    SecureStore.clearOwnTrace(this@SettingsActivity)
                    withContext(Dispatchers.Main) {
                        if (isDestroyed) return@withContext
                        binding.btnDeleteTrace.isEnabled = true
                        binding.tvStatus.text = getString(R.string.delete_all_trace_done) + serverNote
                        Toast.makeText(this@SettingsActivity, R.string.delete_all_trace_done, Toast.LENGTH_LONG).show()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun savePresets(vehicleIdx: Int, walkingIdx: Int, stoppedIdx: Int) {
        SecureStore.saveIntervalPresets(this, vehicleIdx, walkingIdx, stoppedIdx)
    }

    /**
     * Builds the numeric rows of the "Location & map" section: each row is a label + an
     * editable field pre-filled with the current setting, saved as soon as it parses to a
     * positive number.
     */
    private fun setupLocationSettings() {
        val container = binding.llLocationSettings
        val adv = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            visibility = android.view.View.GONE
        }
        fun numRow(labelRes: Int, current: Double, save: (Double) -> Unit) {
            val tv = android.widget.TextView(this).apply {
                text = getString(labelRes)
                textSize = 14f
                setPadding(0, 12, 0, 2)
            }
            val shown = String.format(java.util.Locale.US, "%.6g", current).let {
                if (it.contains('.') && !it.contains('e')) it.trimEnd('0').trimEnd('.') else it
            }
            val et = android.widget.EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
                setText(shown)
                setSingleLine(true)
                imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            }
            // A4-10: saved when the value is COMMITTED (focus leaves the field or "Done"), never
            // on each keystroke (typing "15" used to save "1" first). Invalid input is refused.
            var lastSaved = shown
            fun commit() {
                val txt = et.text?.toString()?.trim().orEmpty()
                if (txt == lastSaved) return
                val v = txt.toDoubleOrNull()
                if (v == null || v <= 0) {
                    et.error = getString(R.string.set_invalid_number)
                    return
                }
                save(v)
                lastSaved = txt
                Toast.makeText(this, getString(R.string.set_saved, getString(labelRes)), Toast.LENGTH_SHORT).show()
            }
            et.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) commit() }
            et.setOnEditorActionListener { _, actionId, _ ->
                if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) commit()
                false
            }
            adv.addView(tv)
            adv.addView(et)
        }
        // A1-12: fixed upload schedule (privacy of movement timing vs. delay).
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_fixed_upload)
            textSize = 14f
            isChecked = SecureStore.loadFixedUploadEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                uiScope.launch(Dispatchers.IO) {
                    SecureStore.saveFixedUploadEnabled(this@SettingsActivity, on)
                    SecureStore.logEvent(this@SettingsActivity, if (on) "fixed_upload_on" else "fixed_upload_off", "")
                    io.github.vipemee.hopmap.sync.SyncScheduler.enqueue(this@SettingsActivity)
                }
            }
        })
        container.addView(android.widget.TextView(this).apply {
            text = getString(R.string.set_fixed_upload_help)
            textSize = 12f
        })
        // F9-6: night mode (PENDING the owner's decision, off by default).
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_night_mode)
            textSize = 14f
            isChecked = SecureStore.loadNightModeEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                uiScope.launch(Dispatchers.IO) { SecureStore.saveNightModeEnabled(this@SettingsActivity, on) }
            }
        })
        container.addView(android.widget.TextView(this).apply {
            text = getString(R.string.set_night_mode_help)
            textSize = 12f
        })
        // F9-4: desktop copy as base + small deltas (off until the desktop app reads them).
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_viewer_delta)
            textSize = 14f
            isChecked = SecureStore.loadViewerDeltaEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                uiScope.launch(Dispatchers.IO) { SecureStore.saveViewerDeltaEnabled(this@SettingsActivity, on) }
            }
        })
        // F6: refuse watch requests; F10: battery in the status (off by default).
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_watch_enabled)
            textSize = 14f
            isChecked = SecureStore.loadWatchEnabled(this@SettingsActivity)
            setOnCheckedChangeListener { _, on -> uiScope.launch(Dispatchers.IO) { SecureStore.saveWatchEnabled(this@SettingsActivity, on) } }
        })
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_status_battery)
            textSize = 14f
            isChecked = SecureStore.loadStatusBattery(this@SettingsActivity)
            setOnCheckedChangeListener { _, on -> uiScope.launch(Dispatchers.IO) { SecureStore.saveStatusBattery(this@SettingsActivity, on) } }
        })
        // F5-5: exact wake-ups while stopped (default off): the cheapest fix if sleep mode delays the checks.
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_stopped_alarm_clock)
            textSize = 14f
            isChecked = SecureStore.loadStoppedAlarmClock(this@SettingsActivity)
            setOnCheckedChangeListener { _, on ->
                uiScope.launch(Dispatchers.IO) {
                    SecureStore.saveStoppedAlarmClock(this@SettingsActivity, on)
                    io.github.vipemee.hopmap.sync.SyncScheduler.enqueue(this@SettingsActivity)
                }
            }
        })
        container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_vehicle_continuous)
            textSize = 14f
            isChecked = SecureStore.loadVehicleContinuousGps(this@SettingsActivity)
            setOnCheckedChangeListener { _, on -> SecureStore.saveVehicleContinuousGps(this@SettingsActivity, on) }
        })
        // A4-10: the engineering values live in a collapsed "Advanced" block, with a reset.
        container.addView(com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            text = getString(R.string.set_advanced_show)
            setOnClickListener {
                val show = adv.visibility != android.view.View.VISIBLE
                adv.visibility = if (show) android.view.View.VISIBLE else android.view.View.GONE
                text = getString(if (show) R.string.set_advanced_hide else R.string.set_advanced_show)
            }
        })
        container.addView(adv)
        adv.addView(com.google.android.material.button.MaterialButton(
            this, null, com.google.android.material.R.attr.borderlessButtonStyle,
        ).apply {
            text = getString(R.string.set_advanced_reset)
            setOnClickListener { confirmResetAdvanced() }
        })
        numRow(R.string.set_fixed_upload_interval, SecureStore.loadFixedUploadIntervalMs(this) / 60_000.0) {
            SecureStore.saveFixedUploadIntervalMs(this, (it * 60_000).toLong())
        }
        adv.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
            text = getString(R.string.set_gnss_relax)
            textSize = 14f
            isChecked = SecureStore.loadGnssDutyParams(this@SettingsActivity).relaxEnabled
            setOnCheckedChangeListener { _, on -> SecureStore.saveGnssRelaxEnabled(this@SettingsActivity, on) }
        })
        numRow(R.string.set_gnss_steady_interval, SecureStore.loadGnssDutyParams(this).steadyMs / 1000.0) {
            SecureStore.saveGnssSteadyIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_gnss_stop, SecureStore.loadGnssDutyParams(this).stationaryStopMs / 1000.0) {
            SecureStore.saveGnssStationaryStopMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_gnss_band, SecureStore.loadGnssDutyParams(this).steadyBandMps.toDouble()) {
            SecureStore.saveGnssSteadyBandMps(this, it.toFloat())
        }
        numRow(R.string.set_gnss_bearing, SecureStore.loadGnssDutyParams(this).steadyBearingDeg.toDouble()) {
            SecureStore.saveGnssSteadyBearingDeg(this, it.toFloat())
        }
        numRow(R.string.set_group_vehicle_upload_interval, SecureStore.loadGroupVehicleUploadIntervalMs(this) / 1000.0) {
            SecureStore.saveGroupVehicleUploadIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_watch_lease, SecureStore.loadWatchLeaseMaxMs(this) / 60_000.0) {
            SecureStore.saveWatchLeaseMaxMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_watch_budget, SecureStore.loadWatchBudgetPerHourMs(this) / 60_000.0) {
            SecureStore.saveWatchBudgetPerHourMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_watch_fix, SecureStore.loadWatchFixIntervalMs(this) / 1000.0) {
            SecureStore.saveWatchFixIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_watch_check, SecureStore.loadWatchCheckMs(this) / 1000.0) {
            SecureStore.saveWatchCheckMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_status_heartbeat, SecureStore.loadStatusHeartbeatMs(this) / 60_000.0) {
            SecureStore.saveStatusHeartbeatMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_night_after,SecureStore.loadNightAfterMs(this) / 60_000.0) {
            SecureStore.saveNightAfterMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_night_interval, SecureStore.loadNightIntervalMs(this) / 60_000.0) {
            SecureStore.saveNightIntervalMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_hist_layout, SecureStore.loadHistLayout(this).toDouble()) {
            SecureStore.saveHistLayout(this, it.toInt())
        }
        numRow(R.string.set_pad_position,SecureStore.loadPadBucketPosition(this).toDouble()) {
            SecureStore.savePadBucketPosition(this, it.toInt())
        }
        numRow(R.string.set_pad_trace, SecureStore.loadPadBucketTrace(this).toDouble()) {
            SecureStore.savePadBucketTrace(this, it.toInt())
        }
        adv.addView(android.widget.TextView(this).apply {
            text = getString(R.string.set_login_hosts)
            textSize = 14f
            setPadding(0, 12, 0, 2)
        })
        adv.addView(android.widget.EditText(this).apply {
            setText(SecureStore.loadLoginExtraHosts(this@SettingsActivity).joinToString(", "))
            setSingleLine(true)
            hint = "sso.example.org, .example.net"
            // Saved when committed (focus leaves the field), not on each keystroke (A4-10).
            setOnFocusChangeListener { v, hasFocus ->
                if (!hasFocus) SecureStore.saveLoginExtraHosts(this@SettingsActivity, (v as android.widget.EditText).text?.toString() ?: "")
            }
        })
        numRow(R.string.set_vehicle_gps_interval, SecureStore.loadVehicleGpsIntervalMs(this) / 1000.0) {
            SecureStore.saveVehicleGpsIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_vehicle_gps_distance, SecureStore.loadVehicleGpsMinDistanceM(this).toDouble()) {
            SecureStore.saveVehicleGpsMinDistanceM(this, it.toFloat())
        }
        numRow(R.string.set_passive_max_age,SecureStore.loadPassiveMaxAgeMs(this) / 1000.0) {
            SecureStore.savePassiveMaxAgeMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_passive_max_accuracy, SecureStore.loadPassiveMaxAccuracyM(this).toDouble()) {
            SecureStore.savePassiveMaxAccuracyM(this, it.toFloat())
        }
        numRow(R.string.set_location_timeout, SecureStore.loadLocationTimeoutS(this).toDouble()) {
            SecureStore.saveLocationTimeoutS(this, it.toLong())
        }
        numRow(R.string.set_max_wait, SecureStore.loadLocationMaxWaitMs(this) / 1000.0) {
            SecureStore.saveLocationMaxWaitMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_good_accuracy, SecureStore.loadGoodAccuracyM(this).toDouble()) {
            SecureStore.saveGoodAccuracyM(this, it.toFloat())
        }
        numRow(R.string.set_fused_interval, SecureStore.loadFusedIntervalMs(this) / 1000.0) {
            SecureStore.saveFusedIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_max_accuracy, SecureStore.loadMaxAccuracyM(this).toDouble()) {
            SecureStore.saveMaxAccuracyM(this, it.toFloat())
        }
        numRow(R.string.set_max_speed, SecureStore.loadMaxSpeedMps(this).toDouble()) {
            SecureStore.saveMaxSpeedMps(this, it.toFloat())
        }
        numRow(R.string.set_non_gps_max_speed, SecureStore.loadNonGpsMaxSpeedMps(this).toDouble()) {
            SecureStore.saveNonGpsMaxSpeedMps(this, it.toFloat())
        }
        numRow(R.string.set_gps_guard, SecureStore.loadGpsGuardMs(this) / 60_000.0) {
            SecureStore.saveGpsGuardMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_stale_repeat, SecureStore.loadStaleRepeatMs(this) / 60_000.0) {
            SecureStore.saveStaleRepeatMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_duplicate_window, SecureStore.loadDuplicateWindowMs(this) / 1000.0) {
            SecureStore.saveDuplicateWindowMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_duplicate_dist, SecureStore.loadDuplicateDistM(this).toDouble()) {
            SecureStore.saveDuplicateDistM(this, it.toFloat())
        }
        numRow(R.string.set_out_of_order, SecureStore.loadOutOfOrderToleranceMs(this) / 1000.0) {
            SecureStore.saveOutOfOrderToleranceMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_vehicle_hold, SecureStore.loadVehicleHoldMs(this) / 60_000.0) {
            SecureStore.saveVehicleHoldMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_thin_dist, SecureStore.loadTraceThinMinDistM(this).toDouble()) {
            SecureStore.saveTraceThinMinDistM(this, it.toFloat())
        }
        numRow(R.string.set_thin_turn, SecureStore.loadTraceThinTurnDeg(this).toDouble()) {
            SecureStore.saveTraceThinTurnDeg(this, it.toFloat())
        }
        numRow(R.string.set_thin_segment, SecureStore.loadTraceThinMinSegmentM(this).toDouble()) {
            SecureStore.saveTraceThinMinSegmentM(this, it.toFloat())
        }
        numRow(R.string.set_thin_hold, SecureStore.loadTraceThinMaxHoldMs(this) / 1000.0) {
            SecureStore.saveTraceThinMaxHoldMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_trace_simplify, SecureStore.loadTraceSimplifyM(this).toDouble()) {
            SecureStore.saveTraceSimplifyM(this, it.toFloat())
        }
        numRow(R.string.set_trace_max_points, SecureStore.loadTraceMaxPoints(this).toDouble()) {
            SecureStore.saveTraceMaxPoints(this, it.toInt())
        }
        numRow(R.string.set_trace_detail_zoom, SecureStore.loadTraceDetailZoom(this).toDouble()) {
            SecureStore.saveTraceDetailZoom(this, it.toFloat())
        }
        numRow(R.string.set_trace_detail_max, SecureStore.loadTraceDetailMaxPoints(this).toDouble()) {
            SecureStore.saveTraceDetailMaxPoints(this, it.toInt())
        }
        numRow(R.string.set_raw_retention, SecureStore.loadRawRetentionDays(this).toDouble()) {
            SecureStore.saveRawRetentionDays(this, it.toInt())
        }
        numRow(R.string.set_raw_max_acc, SecureStore.loadRawMaxAccuracyM(this).toDouble()) {
            SecureStore.saveRawMaxAccuracyM(this, it.toFloat())
        }
        numRow(R.string.set_export_simplify, SecureStore.loadExportSimplifyM(this).toDouble()) {
            SecureStore.saveExportSimplifyM(this, it.toFloat())
        }
        numRow(R.string.set_export_keep_gap, SecureStore.loadExportKeepGapMs(this) / 60_000.0) {
            SecureStore.saveExportKeepGapMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_implied_acc, SecureStore.loadImpliedGoodAccM(this).toDouble()) {
            SecureStore.saveImpliedGoodAccM(this, it.toFloat())
        }
        numRow(R.string.set_implied_window, SecureStore.loadImpliedWindow(this).toDouble()) {
            SecureStore.saveImpliedWindow(this, it.toInt())
        }
        numRow(R.string.set_implied_gap, SecureStore.loadImpliedGapMs(this) / 1000.0) {
            SecureStore.saveImpliedGapMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_implied_gap_max, SecureStore.loadImpliedGapMaxMs(this) / 60_000.0) {
            SecureStore.saveImpliedGapMaxMs(this, (it * 60_000).toLong())
        }
        numRow(R.string.set_implied_pairs, SecureStore.loadImpliedMinPairs(this).toDouble()) {
            SecureStore.saveImpliedMinPairs(this, it.toInt())
        }
        numRow(R.string.set_vehicle_speed,SecureStore.loadVehicleSpeedMps(this).toDouble()) {
            SecureStore.saveVehicleSpeedMps(this, it.toFloat())
        }
        numRow(R.string.set_walking_speed, SecureStore.loadWalkingSpeedMps(this).toDouble()) {
            SecureStore.saveWalkingSpeedMps(this, it.toFloat())
        }
        numRow(R.string.set_still_threshold, SecureStore.loadStillThresholdMps2(this).toDouble()) {
            SecureStore.saveStillThresholdMps2(this, it.toFloat())
        }
        numRow(R.string.set_still_after, SecureStore.loadStillAfterMs(this) / 1000.0) {
            SecureStore.saveStillAfterMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_speed_max_age, SecureStore.loadSpeedMaxAgeMs(this) / 1000.0) {
            SecureStore.saveSpeedMaxAgeMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_upgrade_confirm, SecureStore.loadMovementUpgradeConfirmMs(this) / 1000.0) {
            SecureStore.saveMovementUpgradeConfirmMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_downgrade_after, SecureStore.loadMovementDowngradeAfterMs(this) / 1000.0) {
            SecureStore.saveMovementDowngradeAfterMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_map_poll, SecureStore.loadMapPollMs(this) / 1000.0) {
            SecureStore.saveMapPollMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_trace_min_width, SecureStore.loadTraceMinWidthM(this).toDouble()) {
            SecureStore.saveTraceMinWidthM(this, it.toFloat())
        }
        numRow(R.string.set_murena_http_timeout, SecureStore.loadMurenaHttpTimeoutMs(this) / 1000.0) {
            SecureStore.saveMurenaHttpTimeoutMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_dav_http_timeout, SecureStore.loadDavHttpTimeoutMs(this) / 1000.0) {
            SecureStore.saveDavHttpTimeoutMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_login_poll_interval, SecureStore.loadLoginPollIntervalMs(this) / 1000.0) {
            SecureStore.saveLoginPollIntervalMs(this, (it * 1000).toLong())
        }
        numRow(R.string.set_login_poll_attempts, SecureStore.loadLoginPollMaxAttempts(this).toDouble()) {
            SecureStore.saveLoginPollMaxAttempts(this, it.toInt())
        }
    }

    /** Applies the history depth to the active group session (server-side purge). */
    private fun applyRetentionToSession(days: Int) {
        val session = SecureStore.loadGroupSession(this) ?: return
        SecureStore.saveGroupSession(this, session.copy(retentionDays = days))
        // Also updates the local copy of the group config.
        SecureStore.loadGroupConfig(this)?.let { json ->
            try {
                val config = GroupConfig.fromJson(json)
                if (config.groupId == session.groupId) {
                    SecureStore.saveGroupConfig(this, config.copy(retentionDays = days).toJson())
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "applyRetention local config: ${e.message}")
            }
        }
    }

    /** Shows the group members — from the local config (fallback: config.bin MLS). */
}
