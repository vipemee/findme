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
        binding.spinnerRetention.setSelection(values.indexOf(current).coerceAtLeast(1))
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

        // --- Admin ---
        val session = SecureStore.loadGroupSession(this)
        val isAdmin = session?.role == GroupRole.ADMIN
        binding.adminSection.visibility =
            if (isAdmin && session != null) android.view.View.VISIBLE else android.view.View.GONE
        if (isAdmin && session != null) {
            binding.tvInvite.text = session.inviteLink
            binding.btnCopyInvite.setOnClickListener {
                val link = session.inviteLink
                if (link.isNotEmpty()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("FindMe link", link))
                    Toast.makeText(this, R.string.invite_copied, Toast.LENGTH_SHORT).show()
                }
            }
            binding.btnScanKeyPackages.setOnClickListener { scanJoinRequests(session) }
            binding.btnRemoveMember.setOnClickListener { removeMember(session) }
            loadMembers(session)
        }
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
    private fun loadMembers(session: org.findme.app.mls.GroupSession) {
        uiScope.launch(Dispatchers.IO) {
            try {
                val local = SecureStore.loadGroupConfig(this@SettingsActivity)
                val config = if (local != null) {
                    GroupConfig.fromJson(local)
                } else {
                    val engine = MlsEngines.get()
                    GroupSync.forSession(dav, engine, session, SecureStore.loadAccount(this@SettingsActivity))
                        .readConfig()
                }
                withContext(Dispatchers.Main) {
                    binding.tvMembers.text = if (config.members.isEmpty()) {
                        ""
                    } else {
                        config.members.joinToString("\n") { "${it.memberId.take(8)}… — ${it.role}" }
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "loadMembers: ${e.message}")
            }
        }
    }

    /** Admin: reads the KeyPackages published in keypackages/ and emits Welcome/Commit in mls/. */
    private fun scanJoinRequests(session: org.findme.app.mls.GroupSession) {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, "Sign in first (admin account)", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnScanKeyPackages.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val n = GroupRepository(dav, engine).processJoinRequests(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                )
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = getString(R.string.join_requests_done, n)
                    Toast.makeText(this@SettingsActivity, getString(R.string.join_requests_done, n), Toast.LENGTH_SHORT).show()
                    loadMembers(session)
                }
            } catch (e: MlsEngineUnavailableException) {
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "MLS engine unavailable: ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "scanJoinRequests error: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Error: ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { binding.btnScanKeyPackages.isEnabled = true }
            }
        }
    }

    /** Admin: excludes a member = removal Commit MLS (new epoch) + DELETE of their files. */
    private fun removeMember(session: org.findme.app.mls.GroupSession) {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, R.string.admin_only, Toast.LENGTH_SHORT).show()
            return
        }
        val target = binding.etMemberId.text.toString().trim()
        if (target.isEmpty()) {
            Toast.makeText(this, R.string.member_id_hint, Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnRemoveMember.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                GroupRepository(dav, engine).removeMember(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                    target,
                )
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = getString(R.string.member_excluded, target.take(8))
                    loadMembers(session)
                }
            } catch (e: MlsEngineUnavailableException) {
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "MLS engine unavailable: ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "removeMember error: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Exclusion error: ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { binding.btnRemoveMember.isEnabled = true }
            }
        }
    }
}
