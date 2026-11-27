package org.findme.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.findme.app.R
import org.findme.app.auth.LoginFlowActivity
import org.findme.app.auth.MurenaClient
import org.findme.app.auth.SecureStore
import org.findme.app.databinding.ActivityHomeBinding
import org.findme.app.location.LocationForegroundService
import org.findme.app.mls.GroupConfig
import org.findme.app.mls.GroupRepository
import org.findme.app.mls.GroupRole
import org.findme.app.mls.InviteLink
import org.findme.app.mls.JoinPendingException
import org.findme.app.mls.MlsEngineUnavailableException
import org.findme.app.mls.MlsEngines
import org.findme.app.sync.GroupSync
import org.findme.app.sync.SyncScheduler
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient

/**
 * Écran d'accueil FindMe — étape 1 du MVP : authentification Murena (Login Flow v2 en WebView
 * isolée, aucun mot de passe de compte saisi dans l'app) puis création de groupe (dossier WebDAV
 * + partage public éditable + lien d'invitation, config chiffrée MLS).
 *
 * Le mot de passe d'application reçu est stocké chiffré (SecureStore, Android Keystore) et
 * vérifié par un PROPFIND WebDAV. La rejointe par lien (findme://join#...) arrive à l'étape
 * suivante.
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

        val retentionLabels = resources.getStringArray(R.array.retention_labels)
        val retentionValues = resources.getIntArray(R.array.retention_values)
        binding.spinnerRetention.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            retentionLabels,
        )
        binding.spinnerRetention.setSelection(1) // 30 jours par défaut (ADR 9)

        binding.btnConnect.setOnClickListener { startLogin() }
        binding.btnCreateGroup.setOnClickListener {
            createGroup(retentionValues[binding.spinnerRetention.selectedItemPosition])
        }
        binding.btnCopyInvite.setOnClickListener {
            val link = binding.tvInvite.text.toString()
            if (link.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Lien FindMe", link))
                Toast.makeText(this, "Lien d'invitation copié", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnJoin.setOnClickListener { joinGroup(binding.etInvite.text.toString().trim()) }
        binding.btnScanKeyPackages.setOnClickListener { scanJoinRequests() }
        binding.btnStartSharing.setOnClickListener { startSharing() }
        binding.btnStopSharing.setOnClickListener {
            SecureStore.saveSharingActive(this, false)
            LocationForegroundService.stop(this)
            binding.tvStatus.text = "Partage en direct arrêté."
        }
        binding.btnShowMap.setOnClickListener { showMap() }
        binding.btnRemoveMember.setOnClickListener { removeMember() }
        binding.btnLogout.setOnClickListener {
            SecureStore.clearAll(this)
            account = null
            webdavBase = null
            setGroupSectionEnabled(false)
            binding.tvStatus.text = "Session locale effacée (mot de passe d'application oublié)."
        }

        setGroupSectionEnabled(false)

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

        // Alarme périodique de synchro en arrière-plan (~15 min, setAndAllowWhileIdle, Doze) +
        // redémarrage du service foreground si le partage était actif à la fermeture de l'app
        // (depuis Android 12, un service foreground ne peut plus être lancé depuis BOOT_COMPLETED).
        SyncScheduler.enqueue(this)
        if (SecureStore.loadSharingActive(this)) {
            LocationForegroundService.start(this)
        }
        loadMembers()
    }

    private fun setGroupSectionEnabled(enabled: Boolean) {
        binding.etGroupName.isEnabled = enabled
        binding.spinnerRetention.isEnabled = enabled
        binding.btnCreateGroup.isEnabled = enabled
        binding.btnScanKeyPackages.isEnabled = enabled
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInviteIntent(intent)
    }

    // --- Partage en direct (service foreground) + synchro au premier plan ---

    private val reqPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    // API 29+ : la localisation en arrière-plan se demande séparément, une fois
                    // la localisation au premier plan accordée.
                    reqBackgroundLocation.launch(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
                }
                SecureStore.saveSharingActive(this, true)
                LocationForegroundService.start(this)
                binding.tvStatus.text = "Partage en direct démarré (service foreground, intervalle adaptatif)."
            } else {
                Toast.makeText(this, "Permission localisation refusée", Toast.LENGTH_LONG).show()
            }
        }

    private val reqBackgroundLocation =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { /* best effort */ }

    private fun startSharing() {
        if (SecureStore.loadGroupSession(this) == null) {
            Toast.makeText(this, "Créez ou rejoignez un groupe d'abord", Toast.LENGTH_SHORT).show()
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

    override fun onResume() {
        super.onResume()
        // Polling de synchro au premier plan : 30–60 s (pas de push en MVP, ADR 14 adapté).
        pollJob = uiScope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(45_000)
                val session = SecureStore.loadGroupSession(this@HomeActivity) ?: continue
                try {
                    val engine = MlsEngines.get()
                    GroupSync.forSession(dav, engine, session, SecureStore.loadAccount(this@HomeActivity))
                        .syncPositions(this@HomeActivity)
                } catch (e: Exception) {
                    LogFile.log(TAG, "poll sync: ${e.message}")
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        pollJob?.cancel()
    }

    private var pollJob: Job? = null

    /** Affiche les membres du groupe — depuis la config locale chiffrée (repli : config.bin MLS). */
    private fun loadMembers() {
        val session = SecureStore.loadGroupSession(this) ?: return
        uiScope.launch(Dispatchers.IO) {
            try {
                val local = SecureStore.loadGroupConfig(this@HomeActivity)
                val config = if (local != null) {
                    GroupConfig.fromJson(local)
                } else {
                    val engine = MlsEngines.get()
                    val sync = GroupSync.forSession(dav, engine, session, SecureStore.loadAccount(this@HomeActivity))
                    sync.readConfig()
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

    /** Admin : exclut un membre = Commit MLS de retrait (nouvelle époque) + DELETE de ses fichiers. */
    private fun removeMember() {
        val creds = account
        if (creds == null) {
            Toast.makeText(this, "Réservé à l'admin (compte Murena)", Toast.LENGTH_SHORT).show()
            return
        }
        val target = binding.etMemberId.text.toString().trim()
        if (target.isEmpty()) {
            Toast.makeText(this, "Indiquez le memberId à exclure", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnRemoveMember.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val session = SecureStore.loadGroupSession(this@HomeActivity)
                    ?: throw IllegalStateException("Créez d'abord un groupe")
                GroupRepository(dav, engine).removeMember(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                    target,
                )
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Membre ${target.take(8)}… exclu (nouvelle époque MLS, fichiers supprimés)."
                    loadMembers()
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

    /** Synchronise les positions du groupe puis ouvre la carte (MapLibre). */
    private fun showMap() {
        val session = SecureStore.loadGroupSession(this)
        if (session == null) {
            Toast.makeText(this, "Créez ou rejoignez un groupe d'abord", Toast.LENGTH_SHORT).show()
            return
        }
        binding.tvStatus.text = "Synchronisation des positions…"
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val sync = GroupSync.forSession(dav, engine, session, SecureStore.loadAccount(this@HomeActivity))
                val points = sync.syncPositions(this@HomeActivity, all = true) // carte = toutes les positions
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "${points.length()} position(s) synchronisée(s)."
                    val intent = Intent(this@HomeActivity, MapActivity::class.java)
                    intent.putExtra(MapActivity.EXTRA_POINTS, points.toString())
                    startActivity(intent)
                }
            } catch (e: MlsEngineUnavailableException) {
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "showMap erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Erreur synchro : ${e.message}"
                }
            }
        }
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
                    binding.tvStatus.text =
                        "Connecté à $server en tant que « ${creds.loginName} ».\nWebDAV : $base"
                    binding.btnConnect.text = "Se reconnecter"
                    setGroupSectionEnabled(true)
                    Toast.makeText(this@HomeActivity, "Connexion réussie", Toast.LENGTH_SHORT).show()
                    // Restaure une éventuelle session de groupe
                    val session = SecureStore.loadGroupSession(this@HomeActivity)
                    if (session != null) {
                        binding.etGroupName.setText(session.groupName)
                        binding.tvInvite.text = session.inviteLink
                        loadMembers()
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "verify erreur: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Session invalide : ${e.message}"
                    binding.btnConnect.isEnabled = true
                    setGroupSectionEnabled(false)
                }
            }
        }
    }

    /**
     * Crée un groupe : MLS local (epoch 0) → arborescence WebDAV → config.bin chiffrée +
     * KeyPackage → partage public éditable (OCS) → lien d'invitation findme://join#...
     */
    private fun createGroup(retentionDays: Int) {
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
        binding.btnCreateGroup.isEnabled = false
        binding.tvStatus.text = "Création du groupe « $name »…"

        uiScope.launch(Dispatchers.IO) {
            try {
                // Lève MlsEngineUnavailableException si OpenMLS n'est pas encore branché :
                // on ne crée alors aucun dossier côté serveur (zero-knowledge préservé).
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
                        createdAt = org.findme.app.mls.GroupRepository.isoNow(),
                        members = listOf(
                            org.findme.app.mls.MemberInfo(memberId, null, GroupRole.ADMIN.name, org.findme.app.mls.GroupRepository.isoNow()),
                        ),
                    ).toJson(),
                )
                LogFile.log(TAG, "groupe ${session.groupId} créé, session persistée")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Groupe « $name » créé. Partagez le lien d'invitation :"
                    binding.tvInvite.text = session.inviteLink
                    Toast.makeText(this@HomeActivity, "Groupe créé", Toast.LENGTH_SHORT).show()
                    loadMembers()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "createGroup: moteur MLS indisponible")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                    Toast.makeText(this@HomeActivity, "MLS non branché (TODO OpenMLS)", Toast.LENGTH_LONG).show()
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
            try {
                val engine = MlsEngines.get()
                val memberId = SecureStore.getOrCreateMemberId(this@HomeActivity)
                val session = GroupRepository(dav, engine).joinGroup(invite, memberId)
                SecureStore.saveGroupSession(this@HomeActivity, session)
                SecureStore.saveMlsState(this@HomeActivity, engine.exportState())
                LogFile.log(TAG, "groupe ${session.groupId} rejoint (membre), session persistée")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Groupe « ${session.groupName} » rejoint en tant que membre."
                    binding.etGroupName.setText(session.groupName)
                    binding.tvInvite.text = session.inviteLink
                    Toast.makeText(this@HomeActivity, "Groupe rejoint", Toast.LENGTH_SHORT).show()
                    loadMembers()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "joinGroup: moteur MLS indisponible")
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "Moteur MLS indisponible : ${e.message}"
                    Toast.makeText(this@HomeActivity, "MLS non branché (TODO OpenMLS)", Toast.LENGTH_LONG).show()
                }
            } catch (e: JoinPendingException) {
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

    /** Admin : lit les KeyPackages publiées dans keypackages/ et émet Welcome/Commit dans mls/. */
    private fun scanJoinRequests() {
        val creds = account
        if (creds == null) {
            Toast.makeText(this, "Connectez-vous d'abord (compte admin)", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnScanKeyPackages.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val session = SecureStore.loadGroupSession(this@HomeActivity)
                    ?: throw IllegalStateException("Créez d'abord un groupe")
                val n = GroupRepository(dav, engine).processJoinRequests(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                )
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = "$n demande(s) d'adhésion traitée(s)."
                    Toast.makeText(this@HomeActivity, "$n invitation(s) envoyée(s)", Toast.LENGTH_SHORT).show()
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
}
