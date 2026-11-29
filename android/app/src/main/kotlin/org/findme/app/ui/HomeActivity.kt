package org.findme.app.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.findme.app.R
import org.findme.app.auth.LoginFlowActivity
import org.findme.app.auth.MurenaClient
import org.findme.app.auth.SecureStore
import org.findme.app.databinding.ActivityHomeBinding
import org.findme.app.mls.GroupConfig
import org.findme.app.mls.GroupRepository
import org.findme.app.mls.GroupRole
import org.findme.app.mls.InviteLink
import org.findme.app.mls.JoinPendingException
import org.findme.app.mls.MlsEngine
import org.findme.app.mls.MlsEngineUnavailableException
import org.findme.app.mls.MlsEngines
import org.findme.app.mls.MlsKmpEngine
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

/**
 * Setup screen: sign in to Murena (Login Flow v2 in an isolated WebView, no account password
 * entered in the app), group creation (WebDAV folder + public share +
 * invite link, MLS-encrypted config) or join via a findme://join#... link (no
 * account required). After creation/join, the app opens the map (MapActivity, home screen).
 */
class HomeActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HomeActivity"
        private const val DEFAULT_SERVER = "https://murena.io"
    }

    private lateinit var binding: ActivityHomeBinding
    private val dav = WebDavClient()
    private var account: MurenaClient.AppCredentials? = null
    private var webdavBase: String? = null

    // UI scope owned by the activity (equivalent of lifecycleScope, without the lifecycle-ktx dependency).
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private val loginLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            binding.btnConnect.isEnabled = true
            binding.btnSignup.isEnabled = SecureStore.loadAccount(this) == null
            if (result.resultCode == RESULT_OK) {
                val creds = SecureStore.loadAccount(this)
                if (creds != null) {
                    binding.tvStatus.text =
                        "App password received for « ${creds.loginName} ». Verifying…"
                    verifySession(creds)
                }
            } else {
                binding.tvStatus.text = "Sign-in cancelled or not approved."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.etServer.setText(DEFAULT_SERVER)
        binding.etGroupName.isEnabled = false
        binding.btnCreateGroup.isEnabled = false

        binding.btnConnect.setOnClickListener { startLogin() }
        binding.btnSignup.setOnClickListener { startSignup() }
        binding.btnSignup.isEnabled = SecureStore.loadAccount(this) == null
        binding.btnCreateGroup.setOnClickListener { createGroup() }
        binding.btnJoin.setOnClickListener { joinGroup(binding.etInvite.text.toString().trim()) }

        // findme://join#... link opened from a browser / QR: pre-filled and starts the join.
        handleInviteIntent(intent)

        // If an app password is already saved, verify the session.
        val saved = SecureStore.loadAccount(this)
        if (saved != null) {
            try {
                binding.etServer.setText(MurenaClient.normalizeServerUrl(saved.server))
            } catch (ignored: Exception) {
            }
            binding.tvStatus.text = "Verifying the saved session…"
            verifySession(saved)
            // ADR 16: if the sealed trace is not yet enabled, offer once.
            SealedKeyPrompt.maybePrompt(this, uiScope)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInviteIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // A join request may have been approved by the admin while the app was
        // closed: scan mls/ on every resume of the home screen.
        checkPendingJoin()
    }

    private var pendingJoinCheckRunning = false

    /**
     * If a join is pending (KeyPackage published, Welcome not yet received) and no
     * session is active, try to process the Welcome relayed in mls/: on success,
     * the session is persisted and the map opens.
     */
    private fun checkPendingJoin() {
        if (pendingJoinCheckRunning) return
        if (SecureStore.loadGroupSession(this) != null) return
        val pending = SecureStore.loadPendingJoin(this) ?: return
        val invite = InviteLink.parse(pending.inviteLink) ?: return
        pendingJoinCheckRunning = true
        binding.tvStatus.text = "Checking admin approval…"
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                (engine as? MlsKmpEngine)?.importPendingBundle(pending.bundle)
                val memberId = SecureStore.getOrCreateMemberId(this@HomeActivity)
                val session = GroupRepository(dav, engine).tryCompletePendingJoin(invite, memberId)
                if (session != null) {
                    SecureStore.saveGroupSession(this@HomeActivity, session)
                    SecureStore.saveMlsState(this@HomeActivity, engine.exportState())
                    SecureStore.clearPendingJoin(this@HomeActivity)
                    LogFile.log(TAG, "join approved, group ${session.groupId} joined, session persisted")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@HomeActivity, "Group « ${session.groupName} » joined", Toast.LENGTH_SHORT).show()
                        openMap()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = "Still waiting for admin approval."
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "checkPendingJoin error: ${e.message}")
            } finally {
                pendingJoinCheckRunning = false
            }
        }
    }

    private fun openMap(autoStartSolo: Boolean = false) {
        startActivity(Intent(this, MapActivity::class.java).apply {
            putExtra(MapActivity.EXTRA_AUTO_START_SOLO, autoStartSolo)
        })
        finish()
    }

    /** findme://join#... link: pre-fills the field and starts the join (no account required). */
    private fun handleInviteIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == InviteLink.SCHEME && data.host == InviteLink.HOST) {
            binding.etInvite.setText(data.toString())
            joinGroup(data.toString())
        }
    }

    /**
     * Starts Login Flow v2: init server-side, then opens the isolated WebView
     * (LoginFlowActivity) where the user enters their Murena credentials — never in the app.
     */
    private fun startLogin() {
        val server = try {
            MurenaClient.normalizeServerUrl(binding.etServer.text.toString())
        } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
            return
        }
        binding.etServer.setText(server)

        binding.btnConnect.isEnabled = false
        binding.tvStatus.text = "Requesting sign-in to $server…"

        uiScope.launch(Dispatchers.IO) {
            try {
                val init = MurenaClient.startLoginFlow(server)
                val intent = Intent(this@HomeActivity, LoginFlowActivity::class.java).apply {
                    putExtra(LoginFlowActivity.EXTRA_SERVER, server)
                    putExtra(LoginFlowActivity.EXTRA_LOGIN_URL, init.loginUrl)
                    putExtra(LoginFlowActivity.EXTRA_POLL_ENDPOINT, init.pollEndpoint)
                    putExtra(LoginFlowActivity.EXTRA_POLL_TOKEN, init.pollToken)
                }
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Approve the sign-in in the secure window…"
                    loginLauncher.launch(intent)
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "login flow init error: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Sign-in error: ${e.message}"
                    binding.btnConnect.isEnabled = true
                }
            }
        }
    }

    /**
     * Murena account creation (ADR 15): the server's /signup/ page opens in the WebView
     * isolated from LoginFlowActivity; once the account is created, Login Flow v2 resumes in the
     * same WebView to obtain the app password.
     */
    private fun startSignup() {
        val server = try {
            MurenaClient.normalizeServerUrl(binding.etServer.text.toString())
        } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show()
            return
        }
        binding.etServer.setText(server)
        binding.btnSignup.isEnabled = false
        binding.tvStatus.text = "Creating account on $server…"
        val intent = Intent(this, LoginFlowActivity::class.java).apply {
            putExtra(LoginFlowActivity.EXTRA_SERVER, server)
            putExtra(LoginFlowActivity.EXTRA_SIGNUP_MODE, true)
        }
        loginLauncher.launch(intent)
    }

    /** Verifies the app credentials with a WebDAV PROPFIND. */
    private fun verifySession(creds: MurenaClient.AppCredentials) {
        uiScope.launch(Dispatchers.IO) {
            try {
                val server = MurenaClient.normalizeServerUrl(creds.server)
                val base = dav.findAccountBase(
                    server,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                )
                account = creds
                webdavBase = base
                LogFile.log(TAG, "signed in to $server as ${creds.loginName}, webdav=$base")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Signed in to $server as « ${creds.loginName} »."
                    binding.btnConnect.text = getString(R.string.connect_murena)
                    binding.etGroupName.isEnabled = true
                    binding.btnCreateGroup.isEnabled = true
                    Toast.makeText(this@HomeActivity, "Sign-in successful", Toast.LENGTH_SHORT).show()
                    // Without a group, a Murena account enables solo mode (ADR 15): open the
                    // map and start recording the personal trace.
                    if (SecureStore.loadGroupSession(this@HomeActivity) == null) {
                        openMap(autoStartSolo = true)
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "verify error: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Invalid session: ${e.message}"
                    binding.btnConnect.isEnabled = true
                }
            }
        }
    }

    /**
     * Creates a group: local MLS (epoch 0) → WebDAV tree → encrypted config.bin +
     * KeyPackage → editable public share (OCS) → findme://join#... invite link.
     * The history depth comes from the user setting (Settings).
     */
    private fun createGroup() {
        val creds = account
        val base = webdavBase
        if (creds == null || base == null) {
            Toast.makeText(this, "Sign in first", Toast.LENGTH_SHORT).show()
            return
        }
        val name = binding.etGroupName.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Give the group a name", Toast.LENGTH_SHORT).show()
            return
        }
        val retentionDays = SecureStore.loadUserRetentionDays(this)
        binding.btnCreateGroup.isEnabled = false
        binding.tvStatus.text = "Creating group « $name »…"

        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val memberId = SecureStore.getOrCreateMemberId(this@HomeActivity)
                val session = GroupRepository(dav, engine).createGroup(
                    server = MurenaClient.normalizeServerUrl(creds.server),
                    account = DavCredentials.Account(creds.loginName, creds.appPassword),
                    webdavBase = base,
                    groupName = name,
                    retentionDays = retentionDays,
                    memberId = memberId,
                )
                SecureStore.saveGroupSession(this@HomeActivity, session)
                SecureStore.saveMlsState(this@HomeActivity, engine.exportState())
                // Encrypted local config (config.bin MLS unreadable after a state restore).
                SecureStore.saveGroupConfig(
                    this@HomeActivity,
                    GroupConfig(
                        groupId = session.groupId,
                        name = name,
                        retentionDays = retentionDays,
                        createdBy = memberId,
                        createdAt = GroupRepository.isoNow(),
                        members = listOf(
                            org.findme.app.mls.MemberInfo(memberId, null, GroupRole.ADMIN.name, GroupRepository.isoNow()),
                        ),
                    ).toJson(),
                )
                LogFile.log(TAG, "group ${session.groupId} created, session persisted")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HomeActivity, "Group « $name » created", Toast.LENGTH_SHORT).show()
                    openMap()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "createGroup: MLS engine unavailable")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "MLS engine unavailable: ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "createGroup error: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Group creation error: ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { binding.btnCreateGroup.isEnabled = true }
            }
        }
    }

    /**
     * Joins a group via a findme://join#... link: no account required, the link token
     * serves as the WebDAV identifier. Publishes the MLS KeyPackage then waits for the admin's Welcome.
     */
    private fun joinGroup(link: String) {
        val invite = InviteLink.parse(link)
        if (invite == null) {
            Toast.makeText(this, "Invalid invite link (expected: findme://join#…)", Toast.LENGTH_LONG).show()
            return
        }
        // Guard: don't join your own group (the admin is already a member).
        SecureStore.loadGroupSession(this)?.let { current ->
            if (current.groupId == invite.groupId) {
                Toast.makeText(this, "You are already a member of this group (${current.role}).", Toast.LENGTH_LONG).show()
                return
            }
        }
        binding.btnJoin.isEnabled = false
        binding.tvStatus.text = "Joining via the public link…"
        uiScope.launch(Dispatchers.IO) {
            var engine: MlsEngine? = null
            try {
                engine = MlsEngines.get()
                val memberId = SecureStore.getOrCreateMemberId(this@HomeActivity)
                val session = GroupRepository(dav, engine).joinGroup(invite, memberId)
                SecureStore.saveGroupSession(this@HomeActivity, session)
                SecureStore.saveMlsState(this@HomeActivity, engine.exportState())
                LogFile.log(TAG, "group ${session.groupId} joined (member), session persisted")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HomeActivity, "Group « ${session.groupName} » joined", Toast.LENGTH_SHORT).show()
                    openMap()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "joinGroup: MLS engine unavailable")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "MLS engine unavailable: ${e.message}"
                }
            } catch (e: JoinPendingException) {
                // KeyPackage published but no Welcome yet: persist the request
                // (link + MLS join bundle) to resume on the next app open or background sync cycle.
                
                ((engine as? MlsKmpEngine)?.exportPendingBundle())?.let { bundle ->
                    SecureStore.savePendingJoin(this@HomeActivity, link, bundle)
                    LogFile.log(TAG, "pending join persisted (auto-resume on next cycle)")
                }
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = e.message
                    Toast.makeText(this@HomeActivity, "Waiting for admin approval", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "joinGroup error: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Join error: ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { binding.btnJoin.isEnabled = true }
            }
        }
    }
}
