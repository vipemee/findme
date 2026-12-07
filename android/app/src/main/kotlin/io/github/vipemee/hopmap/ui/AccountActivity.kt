package io.github.vipemee.hopmap.ui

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
import io.github.vipemee.hopmap.R
import io.github.vipemee.hopmap.auth.LoginFlowActivity
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.databinding.ActivityAccountBinding
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * Murena account screen: sign in via Login Flow v2 (isolated WebView — no password is ever
 * entered in the app) or create an account. The account enables the private trace folder
 * (HopMap/solo/) and group administration. Group creation/join lives in HomeActivity ("Group").
 */
class AccountActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "AccountActivity"
        private const val DEFAULT_SERVER = "https://murena.io"
    }

    private lateinit var binding: ActivityAccountBinding
    private val dav = WebDavClient()
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private val loginLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            refreshAccountUi()
            if (result.resultCode == RESULT_OK) {
                val creds = SecureStore.loadAccount(this)
                if (creds != null) {
                    binding.tvStatus.text =
                        "App password received for « ${creds.loginName} ». Verifying…"
                    verifySession(creds)
                    // Back up the local trace (recorded without account) to Murena Workspace.
                    // Local storage stays the primary store; Murena is a copy.
                    uiScope.launch(Dispatchers.IO) {
                        try {
                            val server = MurenaClient.normalizeServerUrl(creds.server)
                            val base = dav.findAccountBase(server, DavCredentials.Account(creds.loginName, creds.appPassword))
                            val solo = io.github.vipemee.hopmap.sync.SoloSync.prepare(this@AccountActivity, dav, creds, base, SecureStore.getOrCreateMemberId(this@AccountActivity))
                            val n = solo.backupLocalTrace(this@AccountActivity)
                            if (n > 0) LogFile.log(TAG, "$n local point(s) backed up to Murena (local kept)")
                        } catch (e: Exception) {
                            LogFile.log(TAG, "backup error: ${e.message}")
                        }
                    }
                    // Fresh login, no group yet: go to the map and start solo recording.
                    // (Re-opening this screen later must NOT bounce back to the map.)
                    if (SecureStore.loadGroupSession(this) == null) {
                        openMap(autoStartSolo = true)
                    }
                }
            } else {
                binding.tvStatus.text = "Sign-in cancelled or not approved."
            }
        }

    /** One button, two roles: "Log in to Murena" when signed out, "Log out" when signed in. */
    private fun refreshAccountUi() {
        val signedIn = SecureStore.loadAccount(this) != null
        binding.btnConnect.setText(if (signedIn) R.string.logout else R.string.log_in_murena)
        // Account creation is only offered while signed out.
        binding.btnSignup.visibility = if (signedIn) android.view.View.GONE else android.view.View.VISIBLE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivityAccountBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.title = getString(R.string.account_title)

        binding.etServer.setText(DEFAULT_SERVER)
        binding.btnConnect.setOnClickListener {
            if (SecureStore.loadAccount(this) != null) {
                confirmLogout()
            } else {
                startLogin()
            }
        }
        binding.btnSignup.setOnClickListener { startSignup() }

        val saved = SecureStore.loadAccount(this)
        if (saved != null) {
            try {
                binding.etServer.setText(MurenaClient.normalizeServerUrl(saved.server))
            } catch (ignored: Exception) {
            }
            binding.tvStatus.text = "Signed in as « ${saved.loginName} »."
        } else {
            binding.tvStatus.text = "Not signed in."
        }
        refreshAccountUi()
    }

    /**
     * Logout, after confirmation: stops recording (service + alarms), revokes the app password
     * on the server, forgets the account-bound secrets and engines — the local trace is KEPT
     * (primary store, ADR 17; "Delete all my trace" in Settings is the explicit way to erase it).
     */
    private fun confirmLogout() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.logout)
            .setMessage(R.string.logout_confirm)
            .setPositiveButton(R.string.logout) { _, _ ->
                binding.btnConnect.isEnabled = false
                uiScope.launch(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                    io.github.vipemee.hopmap.location.LocationForegroundService.stop(this@AccountActivity)
                    io.github.vipemee.hopmap.sync.SyncScheduler.cancel(this@AccountActivity)
                    // While the credentials still work: remove the paired desktop app's copy of the trace.
                    if (io.github.vipemee.hopmap.pairing.Pairing.isPaired(this@AccountActivity)) {
                        runCatching { io.github.vipemee.hopmap.pairing.Pairing.unpair(this@AccountActivity) }
                            .onFailure { LogFile.log(TAG, "logout: unpair failed: ${it.message}") }
                    }
                    val revoked = SecureStore.loadAccount(this@AccountActivity)?.let { MurenaClient.revokeAppPassword(it) } ?: false
                    SecureStore.clearAccountData(this@AccountActivity)
                    WebDavClient.clearAccountBaseCache()
                    // Fresh, empty engines: no MLS state of the old account stays in memory.
                    io.github.vipemee.hopmap.mls.MlsEngines.engine = io.github.vipemee.hopmap.mls.MlsEngines.newGroupEngine(this@AccountActivity)
                    io.github.vipemee.hopmap.mls.MlsEngines.soloEngine = io.github.vipemee.hopmap.mls.MlsEngines.newSoloEngine(this@AccountActivity)
                    LogFile.log(TAG, "logout (app password revoked on server: $revoked)")
                    withContext(Dispatchers.Main) {
                        if (isDestroyed) return@withContext
                        binding.btnConnect.isEnabled = true
                        Toast.makeText(
                            this@AccountActivity,
                            if (revoked) R.string.logout_done else R.string.logout_done_not_revoked,
                            Toast.LENGTH_LONG,
                        ).show()
                        binding.tvStatus.text = "Not signed in."
                        refreshAccountUi()
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun openMap(autoStartSolo: Boolean = false) {
        startActivity(Intent(this, MapActivity::class.java).apply {
            putExtra(MapActivity.EXTRA_AUTO_START_SOLO, autoStartSolo)
        })
        finish()
    }

    /** Starts Login Flow v2: init server-side, then the isolated WebView (LoginFlowActivity). */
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
                val intent = Intent(this@AccountActivity, LoginFlowActivity::class.java).apply {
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

    /** Murena account creation: the /signup/ page opens in the isolated WebView, then Login Flow v2 resumes. */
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
                dav.findAccountBase(server, DavCredentials.Account(creds.loginName, creds.appPassword))
                LogFile.log(TAG, "signed in (server ${runCatching { java.net.URL(server).host }.getOrDefault("?")})")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Signed in to $server as « ${creds.loginName} »."
                    Toast.makeText(this@AccountActivity, "Sign-in successful", Toast.LENGTH_SHORT).show()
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
}
