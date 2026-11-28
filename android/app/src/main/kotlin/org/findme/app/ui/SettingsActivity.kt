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
 * Paramètres de l'app.
 *
 * - Section « Général » (tous) : profondeur d'historique des positions conservé sur le serveur
 *   (appliqué à la session de groupe active et utilisé comme défaut à la création d'un groupe),
 *   et effacement de la session locale.
 * - Section « Administration du groupe » (admin uniquement) : copier le lien d'invitation,
 *   traiter les demandes d'adhésion (KeyPackages -> Welcome/Commit MLS), voir les membres,
 *   exclure un membre (rekey MLS + suppression de ses fichiers).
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

        // --- Général : profondeur d'historique ---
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
                    if (first) { // ne pas réappliquer la valeur initiale au chargement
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

        binding.btnLogout.setOnClickListener {
            SecureStore.clearAll(this)
            Toast.makeText(this, R.string.logout_done, Toast.LENGTH_LONG).show()
            finishAffinity()
        }

        // --- Clé scellée pour la webapp locale (compte Murena requis, mode solo) ---
        val account = SecureStore.loadAccount(this)
        binding.sealedKeySection.visibility =
            if (account != null) android.view.View.VISIBLE else android.view.View.GONE
        if (account != null) {
            binding.btnExportSealedKey.setOnClickListener { promptSealedKeyPassphrase(account) }
        }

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
                    cm.setPrimaryClip(ClipData.newPlainText("Lien FindMe", link))
                    Toast.makeText(this, R.string.invite_copied, Toast.LENGTH_SHORT).show()
                }
            }
            binding.btnScanKeyPackages.setOnClickListener { scanJoinRequests(session) }
            binding.btnRemoveMember.setOnClickListener { removeMember(session) }
            loadMembers(session)
        } else {
            binding.tvStatus.text = getString(R.string.admin_only)
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** Applique la profondeur d'historique à la session de groupe active (purge côté serveur). */
    private fun applyRetentionToSession(days: Int) {
        val session = SecureStore.loadGroupSession(this) ?: return
        SecureStore.saveGroupSession(this, session.copy(retentionDays = days))
        // Met aussi à jour la copie locale de la config du groupe.
        SecureStore.loadGroupConfig(this)?.let { json ->
            try {
                val config = GroupConfig.fromJson(json)
                if (config.groupId == session.groupId) {
                    SecureStore.saveGroupConfig(this, config.copy(retentionDays = days).toJson())
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "applyRetention config locale: ${e.message}")
            }
        }
    }

    /** Affiche les membres du groupe — depuis la config locale (repli : config.bin MLS). */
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

    /** Admin : lit les KeyPackages publiées dans keypackages/ et émet Welcome/Commit dans mls/. */
    private fun scanJoinRequests(session: org.findme.app.mls.GroupSession) {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, "Connectez-vous d'abord (compte admin)", Toast.LENGTH_SHORT).show()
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
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "scanJoinRequests erreur: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Erreur : ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { binding.btnScanKeyPackages.isEnabled = true }
            }
        }
    }

    /**
     * Demande la phrase de passe (2 saisies) puis publie keystore.sealed dans FindMe/solo/.
     * La phrase n'est jamais stockée : elle sert uniquement à sceller l'état MLS localement.
     */
    private fun promptSealedKeyPassphrase(account: MurenaClient.AppCredentials) {
        val layout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
        }
        val et1 = android.widget.EditText(this).apply {
            hint = getString(R.string.sealed_key_passphrase)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val et2 = android.widget.EditText(this).apply {
            hint = getString(R.string.sealed_key_passphrase_confirm)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val cbRemember = android.widget.CheckBox(this).apply {
            text = getString(R.string.sealed_key_remember)
            isChecked = SecureStore.loadSealedKeyPassphrase(this@SettingsActivity) != null
        }
        layout.addView(et1)
        layout.addView(et2)
        layout.addView(cbRemember)

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.export_sealed_key)
            .setView(layout)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val pass = et1.text.toString()
                val confirm = et2.text.toString()
                when {
                    pass.length < 8 -> {
                        Toast.makeText(this, R.string.sealed_key_too_short, Toast.LENGTH_LONG).show()
                    }
                    pass != confirm -> {
                        Toast.makeText(this, R.string.sealed_key_mismatch, Toast.LENGTH_LONG).show()
                    }
                    else -> exportSealedKey(account, pass, cbRemember.isChecked)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Scelle la trace solo avec la phrase et publie keystore.sealed côté WebDAV. */
    private fun exportSealedKey(account: MurenaClient.AppCredentials, passphrase: String, remember: Boolean) {
        SecureStore.saveSealedKeyPassphrase(this, if (remember) passphrase else null)
        binding.btnExportSealedKey.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val base = dav.findAccountBase(account.server, DavCredentials.Account(account.loginName, account.appPassword))
                val solo = SoloSync.prepare(this@SettingsActivity, dav, account, base, SecureStore.getOrCreateMemberId(this@SettingsActivity))
                solo.publishSealedTrace(this@SettingsActivity, passphrase)
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = getString(R.string.sealed_key_done)
                    Toast.makeText(this@SettingsActivity, R.string.sealed_key_done, Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "exportSealedKey erreur: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Erreur : ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { binding.btnExportSealedKey.isEnabled = true }
            }
        }
    }

    /** Admin : exclut un membre = Commit MLS de retrait (nouvelle époque) + DELETE de ses fichiers. */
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
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "removeMember erreur: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Erreur exclusion : ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { binding.btnRemoveMember.isEnabled = true }
            }
        }
    }
}
