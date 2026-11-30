package org.findme.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import kotlinx.coroutines.withContext
import org.findme.app.R
import org.findme.app.auth.MurenaClient
import org.findme.app.auth.SecureStore
import org.findme.app.databinding.ActivitySettingsBinding
import org.findme.app.mls.GroupConfig
import org.findme.app.mls.GroupRepository
import org.findme.app.mls.GroupRole
import org.findme.app.mls.MlsEngineUnavailableException
import org.findme.app.mls.MlsEngines
import org.findme.app.sync.GroupSync
import org.findme.app.sync.SoloSync
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.settings_title)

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

        // --- Danger zone: delete the whole trace (local cache + Murena backup) ---
        binding.btnDeleteTrace.setOnClickListener { confirmDeleteTrace() }
    }

    /** Confirmation dialog, then deletion of the local trace and of FindMe/solo/ on Murena. */
    private fun confirmDeleteTrace() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.delete_all_trace)
            .setMessage(R.string.delete_all_trace_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                binding.btnDeleteTrace.isEnabled = false
                CoroutineScope(Dispatchers.IO).launch {
                    var serverNote = ""
                    try {
                        val account = SecureStore.loadAccount(this@SettingsActivity)
                        if (account != null) {
                            val dav = org.findme.app.webdav.WebDavClient()
                            val base = dav.findAccountBase(
                                account.server,
                                org.findme.app.webdav.DavCredentials.Account(account.loginName, account.appPassword),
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
