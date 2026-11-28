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
 * Écran de configuration : connexion à Murena (Login Flow v2 en WebView isolée, aucun mot de
 * passe de compte saisi dans l'app), création de groupe (dossier WebDAV + partage public +
 * lien d'invitation, config chiffrée MLS) ou rejointe via un lien findme://join#... (aucun
 * compte requis). Après création/rejointe, l'app ouvre la carte (MapActivity, écran d'accueil).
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

    // Scope UI propre à l'activité (équivalent de lifecycleScope, sans dépendance lifecycle-ktx).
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
                        "Mot de passe d'application reçu pour « ${creds.loginName} ». Vérification…"
                    verifySession(creds)
                }
            } else {
                binding.tvStatus.text = "Connexion annulée ou non validée."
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

        // Lien findme://join#... ouvert depuis un navigateur / QR : pré-rempli et lance la rejointe.
        handleInviteIntent(intent)

        // Si un mot de passe d'application est déjà enregistré, on vérifie la session.
        val saved = SecureStore.loadAccount(this)
        if (saved != null) {
            try {
                binding.etServer.setText(MurenaClient.normalizeServerUrl(saved.server))
            } catch (ignored: Exception) {
            }
            binding.tvStatus.text = "Vérification de la session enregistrée…"
            verifySession(saved)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInviteIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Une demande d'adhésion peut avoir été validée par l'admin pendant que l'app était
        // fermée : on scrute mls/ à chaque reprise de l'écran d'accueil.
        checkPendingJoin()
    }

    private var pendingJoinCheckRunning = false

    /**
     * Si une jointure est en attente (KeyPackage publiée, Welcome pas encore arrivé) et qu'aucune
     * session n'est active, tente de traiter le Welcome relayé dans mls/ : en cas de succès,
     * la session est persistée et la carte s'ouvre.
     */
    private fun checkPendingJoin() {
        if (pendingJoinCheckRunning) return
        if (SecureStore.loadGroupSession(this) != null) return
        val pending = SecureStore.loadPendingJoin(this) ?: return
        val invite = InviteLink.parse(pending.inviteLink) ?: return
        pendingJoinCheckRunning = true
        binding.tvStatus.text = "Vérification de la validation de l'admin…"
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
                    LogFile.log(TAG, "adhésion validée, groupe ${session.groupId} rejoint, session persistée")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@HomeActivity, "Groupe « ${session.groupName} » rejoint", Toast.LENGTH_SHORT).show()
                        openMap()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = "Toujours en attente de validation par l'admin."
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "checkPendingJoin erreur: ${e.message}")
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

    /** Lien findme://join#... : pré-remplit le champ et lance la rejointe (aucun compte requis). */
    private fun handleInviteIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == InviteLink.SCHEME && data.host == InviteLink.HOST) {
            binding.etInvite.setText(data.toString())
            joinGroup(data.toString())
        }
    }

    /**
     * Lance le Login Flow v2 : init côté serveur, puis ouverture de la WebView isolée
     * (LoginFlowActivity) où l'utilisateur saisit ses identifiants Murena — jamais dans l'app.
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
        binding.tvStatus.text = "Demande de connexion à $server…"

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
                    binding.tvStatus.text = "Validez la connexion dans la fenêtre sécurisée…"
                    loginLauncher.launch(intent)
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "init login flow erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Erreur de connexion : ${e.message}"
                    binding.btnConnect.isEnabled = true
                }
            }
        }
    }

    /**
     * Création de compte Murena (ADR 15) : la page /signup/ du serveur s'ouvre dans la WebView
     * isolée de LoginFlowActivity ; une fois le compte créé, le Login Flow v2 reprend dans la
     * même WebView pour obtenir le mot de passe d'application.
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
        binding.tvStatus.text = "Création de compte sur $server…"
        val intent = Intent(this, LoginFlowActivity::class.java).apply {
            putExtra(LoginFlowActivity.EXTRA_SERVER, server)
            putExtra(LoginFlowActivity.EXTRA_SIGNUP_MODE, true)
        }
        loginLauncher.launch(intent)
    }

    /** Vérifie les identifiants d'application par un PROPFIND WebDAV. */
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
                LogFile.log(TAG, "connecté à $server en tant que ${creds.loginName}, webdav=$base")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Connecté à $server en tant que « ${creds.loginName} »."
                    binding.btnConnect.text = getString(R.string.connect_murena)
                    binding.etGroupName.isEnabled = true
                    binding.btnCreateGroup.isEnabled = true
                    Toast.makeText(this@HomeActivity, "Connexion réussie", Toast.LENGTH_SHORT).show()
                    // Sans groupe, un compte Murena active le mode solo (ADR 15) : on ouvre la
                    // carte et on démarre l'enregistrement de la trace personnelle.
                    if (SecureStore.loadGroupSession(this@HomeActivity) == null) {
                        openMap(autoStartSolo = true)
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "verify erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Session invalide : ${e.message}"
                    binding.btnConnect.isEnabled = true
                }
            }
        }
    }

    /**
     * Crée un groupe : MLS local (epoch 0) → arborescence WebDAV → config.bin chiffrée +
     * KeyPackage → partage public éditable (OCS) → lien d'invitation findme://join#...
     * La profondeur d'historique vient du réglage utilisateur (Paramètres).
     */
    private fun createGroup() {
        val creds = account
        val base = webdavBase
        if (creds == null || base == null) {
            Toast.makeText(this, "Connectez-vous d'abord", Toast.LENGTH_SHORT).show()
            return
        }
        val name = binding.etGroupName.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Donnez un nom au groupe", Toast.LENGTH_SHORT).show()
            return
        }
        val retentionDays = SecureStore.loadUserRetentionDays(this)
        binding.btnCreateGroup.isEnabled = false
        binding.tvStatus.text = "Création du groupe « $name »…"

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
                // Config locale chiffrée (config.bin MLS illisible après restauration d'état).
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
                LogFile.log(TAG, "groupe ${session.groupId} créé, session persistée")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HomeActivity, "Groupe « $name » créé", Toast.LENGTH_SHORT).show()
                    openMap()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "createGroup: moteur MLS indisponible")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "createGroup erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Erreur création de groupe : ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { binding.btnCreateGroup.isEnabled = true }
            }
        }
    }

    /**
     * Rejoint un groupe via un lien findme://join#... : aucun compte requis, le token du lien
     * public sert d'identifiant WebDAV. Publie la KeyPackage MLS puis attend le Welcome de l'admin.
     */
    private fun joinGroup(link: String) {
        val invite = InviteLink.parse(link)
        if (invite == null) {
            Toast.makeText(this, "Lien d'invitation invalide (attendu : findme://join#…)", Toast.LENGTH_LONG).show()
            return
        }
        // Garde-fou : on ne rejoint pas son propre groupe (l'admin est déjà membre).
        SecureStore.loadGroupSession(this)?.let { current ->
            if (current.groupId == invite.groupId) {
                Toast.makeText(this, "Vous êtes déjà membre de ce groupe (${current.role}).", Toast.LENGTH_LONG).show()
                return
            }
        }
        binding.btnJoin.isEnabled = false
        binding.tvStatus.text = "Rejointe via le lien public…"
        uiScope.launch(Dispatchers.IO) {
            var engine: MlsEngine? = null
            try {
                engine = MlsEngines.get()
                val memberId = SecureStore.getOrCreateMemberId(this@HomeActivity)
                val session = GroupRepository(dav, engine).joinGroup(invite, memberId)
                SecureStore.saveGroupSession(this@HomeActivity, session)
                SecureStore.saveMlsState(this@HomeActivity, engine.exportState())
                LogFile.log(TAG, "groupe ${session.groupId} rejoint (membre), session persistée")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HomeActivity, "Groupe « ${session.groupName} » rejoint", Toast.LENGTH_SHORT).show()
                    openMap()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "joinGroup: moteur MLS indisponible")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                }
            } catch (e: JoinPendingException) {
                // KeyPackage publiée mais pas de Welcome pour l'instant : on persiste la demande
                // (lien + bundle de jointure MLS) pour la reprendre à la prochaine ouverture de
                // l'app ou au prochain cycle de synchro arrière-plan.
                ((engine as? MlsKmpEngine)?.exportPendingBundle())?.let { bundle ->
                    SecureStore.savePendingJoin(this@HomeActivity, link, bundle)
                    LogFile.log(TAG, "jointure en attente persistée (reprise auto au prochain cycle)")
                }
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = e.message
                    Toast.makeText(this@HomeActivity, "En attente de validation par l'admin", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "joinGroup erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Erreur rejointe : ${e.message}"
                }
            } finally {
                withContext(Dispatchers.Main) { binding.btnJoin.isEnabled = true }
            }
        }
    }
}
