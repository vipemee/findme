package io.github.vipemee.hopmap.ui

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.vipemee.hopmap.R
import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.databinding.ActivityHomeBinding
import io.github.vipemee.hopmap.mls.GroupConfig
import io.github.vipemee.hopmap.mls.GroupRepository
import io.github.vipemee.hopmap.mls.GroupRole
import io.github.vipemee.hopmap.mls.InviteLink
import io.github.vipemee.hopmap.mls.JoinPendingException
import io.github.vipemee.hopmap.mls.MlsEngine
import io.github.vipemee.hopmap.mls.MlsEngineUnavailableException
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.mls.MlsKmpEngine
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.util.friendlyError
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * Group screen: create a group (Murena account required — sign in from the "Account" menu)
 * and invite members by e-mail (the mail composer opens pre-filled with the hopmap://join#...
 * link). A hopmap://join#... link opened on the member's device shows an accept/decline
 * dialog here. After creation/join, the app opens the map (MapActivity, home screen).
 * Account management lives in AccountActivity.
 */
class HomeActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HomeActivity"
    }

    private lateinit var binding: ActivityHomeBinding
    private val dav = WebDavClient()

    // Result of the mail-app chooser: when the user comes back from the mail app,
    // a pending navigation to the map is executed (group creation flow).
    private var openMapAfterMail = false
    // Invitation e-mails still to send (recipient, group name, personal link), one at a time.
    private val pendingInviteMails = ArrayDeque<Triple<String, String, String>>()
    private val mailLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        if (pendingInviteMails.isNotEmpty()) {
            sendNextInviteEmail()
        } else if (openMapAfterMail) {
            openMapAfterMail = false
            openMap()
        }
    }

    private fun sendNextInviteEmail() {
        val (to, groupName, link) = pendingInviteMails.removeFirstOrNull() ?: run {
            if (openMapAfterMail) { openMapAfterMail = false; openMap() }
            return
        }
        sendInviteEmail(arrayOf(to), groupName, link)
    }

    // UI scope owned by the activity (equivalent of lifecycleScope, without the lifecycle-ktx dependency).
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivityHomeBinding.inflate(layoutInflater)
        setContentView(binding.root)
        supportActionBar?.title = getString(R.string.group_title)

        // Group creation needs a Murena account (admin side); join does too now
        // (the account email names the KeyPackage for verification by the admin).
        // The button stays visible but looks disabled and explains why when tapped.
        val hasAccount = SecureStore.loadAccount(this) != null
        binding.btnCreateGroup.alpha = if (hasAccount) 1f else 0.5f
        if (!hasAccount) {
            binding.tvStatus.text = "Group creation requires a Murena account."
        }

        binding.btnCreateGroup.setOnClickListener { createGroup() }
        // Leave group: members only. The admin manages (and deletes) the group from its own page.
        binding.btnLeaveGroup.setOnClickListener { SecureStore.loadGroupSession(this)?.let { confirmLeaveGroup(it) } }

        // A pending creation from a previous run can no longer complete (its coroutine died
        // with the previous activity instance) — drop it so it doesn't linger in the list.
        if (SecureStore.loadPendingGroupCreation(this) != null) {
            LogFile.log(TAG, "dropping stale pending group creation")
            SecureStore.clearPendingGroupCreation(this)
        }

        renderGroups()

        // hopmap://join#... link opened from a browser / e-mail client: accept/decline dialog.
        handleInviteIntent(intent)
    }

    /**
     * "My groups" list: groups created (ADMIN) or joined (MEMBER). Clicking a group makes it
     * the active session; for a group we ADMINISTER, the tap opens its administration page.
     */
    private fun renderGroups() {
        val container = binding.llGroupsList
        container.removeAllViews()
        // The active session always appears, even if it predates the list feature.
        val active0 = SecureStore.loadGroupSession(this)
        val groups = SecureStore.loadGroupSessions(this).toMutableList()
        if (active0 != null && groups.none { it.groupId == active0.groupId }) {
            groups.add(active0)
            SecureStore.addGroupSession(this, active0)
        }
        // A group being created appears as "creation in progress" and is NOT actionable.
        SecureStore.loadPendingGroupCreation(this)?.let { pendingName ->
            container.addView(android.widget.TextView(this).apply {
                text = getString(R.string.group_creation_pending, pendingName)
                textSize = 15f
                setPadding(8, 12, 8, 12)
                setTypeface(null, android.graphics.Typeface.ITALIC)
            })
        }
        if (groups.isEmpty()) {
            if (SecureStore.loadPendingGroupCreation(this) == null) {
                container.addView(android.widget.TextView(this).apply {
                    text = getString(R.string.no_groups_yet)
                    textSize = 13f
                })
            }
            return
        }
        val active = SecureStore.loadGroupSession(this)?.groupId
        for (g in groups) {
            container.addView(android.widget.TextView(this).apply {
                val mark = if (g.groupId == active) "▶ " else ""
                text = "$mark${g.groupName.ifEmpty { g.groupId.take(8) }} (${g.role})"
                textSize = 15f
                setPadding(8, 12, 8, 12)
                isClickable = true
                setOnClickListener {
                    SecureStore.saveGroupSession(this@HomeActivity, g) // make it active
                    if (g.role == io.github.vipemee.hopmap.mls.GroupRole.ADMIN) {
                        // Admin: open the administration page of the selected group.
                        startActivity(Intent(this@HomeActivity, GroupAdminActivity::class.java))
                    } else {
                        renderGroups()
                    }
                }
            })
            // A1-7: per-group consent to send MY position (off after a join until the user says yes).
            container.addView(com.google.android.material.materialswitch.MaterialSwitch(this).apply {
                text = getString(R.string.group_share_switch)
                textSize = 13f
                setPadding(24, 0, 8, 8)
                isChecked = SecureStore.isGroupSharingEnabled(this@HomeActivity, g.groupId)
                setOnCheckedChangeListener { _, on ->
                    uiScope.launch(Dispatchers.IO) {
                        SecureStore.setGroupSharingEnabled(this@HomeActivity, g.groupId, on)
                        SecureStore.logEvent(this@HomeActivity, if (on) "group_sharing_on" else "group_sharing_off", g.groupId.take(8))
                    }
                }
            })
            // A1-8: safety numbers, for every group (A0-5: each group has its own engine).
            run {
                val engine = runCatching { io.github.vipemee.hopmap.mls.MlsEngines.forGroup(g.groupId) }.getOrNull()
                val changed = engine?.let { io.github.vipemee.hopmap.mls.MemberKeyCheck.check(this, it, g.groupId) }.orEmpty()
                if (changed.isNotEmpty()) {
                    container.addView(android.widget.TextView(this).apply {
                        text = getString(R.string.verify_key_changed_banner, changed.size)
                        textSize = 13f
                        setTextColor(0xFFB3261E.toInt())
                        setPadding(24, 0, 8, 4)
                    })
                }
                container.addView(android.widget.TextView(this).apply {
                    text = getString(R.string.verify_members_link)
                    textSize = 13f
                    setPadding(24, 0, 8, 12)
                    setTextColor(com.google.android.material.color.MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
                    isClickable = true
                    setOnClickListener { if (engine != null) showVerifyDialog(g, engine, changed) }
                })
            }
        }
    }

    /**
     * A1-8: group check code (epoch authenticator: identical on every member's phone) and one
     * safety number per member, to compare in person or on a call.
     */
    private fun showVerifyDialog(g: io.github.vipemee.hopmap.mls.GroupSession, engine: io.github.vipemee.hopmap.mls.MlsEngine, changed: Set<String>) {
        val sn = io.github.vipemee.hopmap.mls.SafetyNumbers
        val keys = engine.memberSignatureKeys()
        val verified = SecureStore.loadMemberKeys(this, g.groupId).verified
        val ids = engine.memberIds()
        val sb = StringBuilder()
        engine.epochAuthenticator()?.let { sb.append(getString(R.string.verify_group_code, sn.groupCheckCode(it), engine.epoch)).append("\n\n") }
        ids.forEachIndexed { i, id ->
            val who = when {
                id.equals(g.memberId, ignoreCase = true) -> getString(R.string.verify_you)
                i == 0 -> getString(R.string.verify_creator)
                else -> getString(R.string.verify_member)
            }
            val mark = when (id) {
                in changed -> " ⚠ " + getString(R.string.verify_changed)
                in verified -> " ✓"
                else -> ""
            }
            sb.append("$who ${id.take(8)}$mark\n")
            keys[id]?.let { sb.append(sn.of(id, it)).append("\n\n") }
        }
        sb.append(getString(R.string.verify_howto))
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.verify_title, g.groupName.ifEmpty { g.groupId.take(8) }))
            .setMessage(sb.toString())
            .setPositiveButton(R.string.verify_mark_all) { _, _ ->
                io.github.vipemee.hopmap.mls.MemberKeyCheck.acceptAll(this, engine, g.groupId)
                SecureStore.logEvent(this, "members_verified", g.groupId.take(8))
                renderGroups()
            }
            .setNegativeButton(R.string.verify_close, null)
            .show()
    }

    /**
     * Opens the system mail composer pre-filled with the invitation e-mail: recipients,
     * subject and body containing the hopmap://join#... link. The link is what opens this
     * app on the member's device (accept/decline dialog) — a server-generated web link
     * would not, so the e-mail is sent from the admin's own mail account on this device.
     */
    private fun sendInviteEmail(emails: Array<String>, groupName: String, link: String) {
        if (link.isEmpty()) {
            Toast.makeText(this, "No invite link for this group (recreate the group).", Toast.LENGTH_LONG).show()
            return
        }
        val text = getString(R.string.email_body, groupName, link)
        // HTML body too: many mail clients only hyperlink anchors in HTML parts, so the
        // hopmap:// link is clickable there; the plain-text part remains as a fallback.
        val html = getString(R.string.email_body_html, groupName, link, link)
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = android.net.Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, emails)
            putExtra(Intent.EXTRA_SUBJECT, getString(R.string.email_subject, groupName))
            putExtra(Intent.EXTRA_TEXT, text)
            putExtra("android.intent.extra.HTML", html)
        }
        try {
            mailLauncher.launch(Intent.createChooser(intent, getString(R.string.send_invitation)))
        } catch (e: Exception) {
            Toast.makeText(this, R.string.no_mail_app, Toast.LENGTH_LONG).show()
            pendingInviteMails.clear()
            if (openMapAfterMail) {
                openMapAfterMail = false
                openMap()
            }
        }
    }

    /**
     * hopmap://join#... link opened on this device: asks the user to accept or refuse
     * the invitation before anything is published server-side.
     */
    private fun showInviteDialog(link: String) {
        val invite = InviteLink.parse(link)
        val ownServer = SecureStore.loadAccount(this)?.server
        val message = if (invite == null) {
            getString(R.string.invite_dialog_message)
        } else {
            // A1-7: who invites, to what, on which server. The inviter and name come from the
            // link itself (display only); the server's folder share is what actually binds.
            getString(
                R.string.invite_dialog_details,
                invite.inviter ?: getString(R.string.invite_unknown),
                invite.groupName ?: getString(R.string.invite_unknown),
                (invite.server ?: ownServer)?.let { android.net.Uri.parse(it).host ?: it }
                    ?: getString(R.string.invite_unknown),
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.invite_dialog_title)
            .setMessage(message)
            .setPositiveButton(R.string.accept) { _, _ -> joinGroup(link) }
            .setNegativeButton(R.string.refuse) { _, _ ->
                invite?.let { dismissedInvites += it.groupId.lowercase() }
                Toast.makeText(this, R.string.invite_refused, Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    /** Member: removes own shared files and clears the local session (private trace kept). */
    private fun confirmLeaveGroup(session: io.github.vipemee.hopmap.mls.GroupSession) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.leave_group)
            .setMessage(getString(R.string.leave_group_confirm, session.groupName.ifEmpty { session.groupId.take(8) }))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val creds = SecureStore.loadAccount(this)
                uiScope.launch(Dispatchers.IO) {
                    try {
                        if (creds != null) {
                            GroupRepository(dav, MlsEngines.forGroup(session.groupId)).leaveGroup(
                                session, DavCredentials.Account(creds.loginName, creds.appPassword),
                            )
                        }
                        SecureStore.clearGroupSession(this@HomeActivity)
                        SecureStore.removeGroupSession(this@HomeActivity, session.groupId)
                        MlsEngines.forget(this@HomeActivity, session.groupId) // A0-5
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@HomeActivity, R.string.group_left, Toast.LENGTH_LONG).show()
                            finish()
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "leaveGroup error: ${e.message}")
                        withContext(Dispatchers.Main) { binding.tvStatus.text = "Error: ${e.message}" }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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
        checkInvitations()
        startPendingJoinWatch()
        renderGroups()
        // Leave group: members only (the admin manages/deletes the group from its own page).
        binding.btnLeaveGroup.visibility =
            if (SecureStore.loadGroupSession(this)?.role == io.github.vipemee.hopmap.mls.GroupRole.MEMBER)
                android.view.View.VISIBLE else android.view.View.GONE
    }

    private var pendingJoinCheckRunning = false
    private var pendingJoinWatch: kotlinx.coroutines.Job? = null

    override fun onPause() {
        pendingJoinWatch?.cancel()
        super.onPause()
    }

    /**
     * While a join request waits for the admin: shows "Check now" / "Cancel join request" and
     * re-checks by itself at the map poll interval (a setting), so the screen never stays stale
     * after the admin approved — and the user is never locked in this screen.
     */
    private fun startPendingJoinWatch() {
        pendingJoinWatch?.cancel()
        val waiting = SecureStore.loadPendingJoin(this) != null && SecureStore.loadGroupSession(this) == null
        binding.llPendingJoin.visibility = if (waiting) android.view.View.VISIBLE else android.view.View.GONE
        if (!waiting) return
        binding.btnCheckJoin.setOnClickListener { checkPendingJoin() }
        binding.btnCancelJoin.setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setMessage(R.string.join_cancel_confirm)
                .setPositiveButton(R.string.join_cancel) { _, _ ->
                    SecureStore.clearPendingJoin(this)
                    LogFile.log(TAG, "pending join request cancelled by the user")
                    binding.tvStatus.text = ""
                    startPendingJoinWatch()
                    checkInvitations()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        pendingJoinWatch = uiScope.launch {
            while (true) {
                val interval = withContext(Dispatchers.IO) { SecureStore.loadMapPollMs(this@HomeActivity) }
                kotlinx.coroutines.delay(interval)
                checkPendingJoin()
                if (SecureStore.loadPendingJoin(this@HomeActivity) == null) {
                    binding.llPendingJoin.visibility = android.view.View.GONE
                }
            }
        }
    }

    private var inviteCheckRunning = false
    private val dismissedInvites = mutableSetOf<String>() // groups refused during this app run

    /**
     * In-app invitations: looks on the server for invitations addressed to this account (a
     * folder share carrying an invitation note, or an invite file left by this account's other
     * device) and opens the accept/refuse dialog by itself — no e-mail link to click.
     */
    private fun checkInvitations() {
        if (inviteCheckRunning || SecureStore.loadPendingJoin(this) != null) return
        val creds = SecureStore.loadAccount(this) ?: return
        inviteCheckRunning = true
        uiScope.launch(Dispatchers.IO) {
            try {
                val account = DavCredentials.Account(creds.loginName, creds.appPassword)
                val base = dav.findAccountBase(creds.server, account)
                val known = (SecureStore.loadGroupSessions(this@HomeActivity).map { it.groupId } +
                    listOfNotNull(SecureStore.loadGroupSession(this@HomeActivity)?.groupId))
                    .map { it.lowercase() }.toSet() + dismissedInvites
                val link = GroupRepository(dav, MlsEngines.get())
                    .findPendingInvites(creds.server, account, base, known).firstOrNull()
                if (link != null) withContext(Dispatchers.Main) { showInviteDialog(link) }
            } catch (e: Exception) {
                LogFile.log(TAG, "checkInvitations: ${e.message}")
            } finally {
                inviteCheckRunning = false
            }
        }
    }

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
                val engine = MlsEngines.fresh() // A0-5: never the active group's engine
                (engine as? MlsKmpEngine)?.importPendingBundle(pending.bundle)
                val memberId = SecureStore.groupMemberId(this@HomeActivity, invite.groupId) // A1-12
                val creds = SecureStore.loadAccount(this@HomeActivity) ?: return@launch
                val account = DavCredentials.Account(creds.loginName, creds.appPassword)
                val base = dav.findAccountBase(creds.server, account)
                val session = GroupRepository(dav, engine).tryCompletePendingJoin(
                    invite, memberId, creds.loginName, account, creds.server, base,
                    SecureStore.loadUserRetentionDays(this@HomeActivity),
                )
                if (session != null) {
                    MlsEngines.register(engine) // A0-5: before the session becomes active
                    SecureStore.saveGroupSession(this@HomeActivity, session)
                    SecureStore.addGroupSession(this@HomeActivity, session)
                    SecureStore.clearPendingJoin(this@HomeActivity)
                    LogFile.log(TAG, "join approved, group ${session.groupId.take(8)} joined, session persisted")
                    io.github.vipemee.hopmap.sync.GroupSync.publishLastKnownNow(this@HomeActivity, dav, engine, session)
                    GroupRepository(dav, engine).deleteOwnDeviceInvite(base, session.groupId, account) // invitation used
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@HomeActivity, "Group « ${session.groupName} » joined", Toast.LENGTH_SHORT).show()
                        askGroupSharingThenOpenMap(session)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = "Still waiting for admin approval."
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "checkPendingJoin error: ${e.message}")
                // Group folder deleted by the admin (404): revoke the pending join request.
                if (e.message?.contains("404") == true) {
                    SecureStore.clearPendingJoin(this@HomeActivity)
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = "The group no longer exists (deleted by its admin). Join request revoked."
                        Toast.makeText(this@HomeActivity, "The group no longer exists (deleted by its admin).", Toast.LENGTH_LONG).show()
                    }
                } else {
                    // A4-12: no longer swallowed — the request is kept and retried, but the user sees why it stalls.
                    withContext(Dispatchers.Main) {
                        binding.tvStatus.text = getString(R.string.pending_join_error, friendlyError(e))
                    }
                }
            } finally {
                pendingJoinCheckRunning = false
            }
        }
    }

    /** A1-7: joining a group never starts sending positions to it; the member says yes explicitly. */
    private fun askGroupSharingThenOpenMap(session: io.github.vipemee.hopmap.mls.GroupSession) {
        if (isFinishing || isDestroyed) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.group_share_ask_title)
            .setMessage(getString(R.string.group_share_ask_msg, session.groupName))
            .setCancelable(false)
            .setPositiveButton(R.string.group_share_yes) { _, _ ->
                uiScope.launch(Dispatchers.IO) {
                    SecureStore.setGroupSharingEnabled(this@HomeActivity, session.groupId, true)
                    withContext(Dispatchers.Main) { openMap() }
                }
            }
            .setNegativeButton(R.string.group_share_not_now) { _, _ -> openMap() }
            .show()
    }

    private fun openMap(autoStartSolo: Boolean = false) {
        startActivity(Intent(this, MapActivity::class.java).apply {
            putExtra(MapActivity.EXTRA_AUTO_START_SOLO, autoStartSolo)
        })
        finish()
    }

    /** hopmap://join#... link: shows the accept/refuse invitation dialog (nothing is sent until Accept). */
    private fun handleInviteIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == InviteLink.SCHEME && data.host == InviteLink.HOST) {
            showInviteDialog(data.toString())
        }
    }

    /**
     * Creates a group: local MLS (epoch 0) → WebDAV tree → encrypted config.bin +
     * KeyPackage → editable public share (OCS) → hopmap://join#... invite link.
     * The history depth comes from the user setting (Settings).
     */
    private fun createGroup() {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(
                this,
                "Creating a group requires a Murena account (you become its admin). Sign in via the Account menu (person icon, top bar).",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val name = binding.etGroupName.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Give the group a name", Toast.LENGTH_SHORT).show()
            return
        }
        // Optional members entered at creation (Murena logins or e-mails, comma separated):
        // each is resolved to an account uid, shared the folder, and invited by e-mail after creation.
        val memberEmails = binding.etMemberEmails.text.toString()
            .split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (memberEmails.isEmpty()) {
            performCreateGroup(creds, name, memberEmails, emptyMap())
            return
        }
        // Look every member up BEFORE creating anything, so a typo or an unknown account is
        // reported instead of being silently skipped.
        binding.btnCreateGroup.isEnabled = false
        binding.tvStatus.text = getString(R.string.lookup_in_progress)
        uiScope.launch(Dispatchers.IO) {
            val account = DavCredentials.Account(creds.loginName, creds.appPassword)
            val repo = GroupRepository(dav, MlsEngines.get())
            val resolved = LinkedHashMap<String, WebDavClient.AccountSuggestion>()
            val unresolved = mutableListOf<String>()
            try {
                for (input in memberEmails) {
                    if (GroupRepository.isOwnAccount(input, creds.loginName)) {
                        // This account's other device: no lookup, no share needed.
                        resolved[input] = WebDavClient.AccountSuggestion(
                            uid = creds.loginName, label = getString(R.string.own_account_label), unique = input,
                        )
                        continue
                    }
                    val lookup = repo.lookupAccounts(creds.server, account, input, retryOnLocalPart = true)
                    val match = lookup.exact ?: lookup.candidates.singleOrNull()
                    if (match != null) resolved[input] = match else unresolved += input
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "member lookup error: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.btnCreateGroup.isEnabled = true
                    binding.tvStatus.text = ""
                    Toast.makeText(this@HomeActivity, getString(R.string.lookup_failed, friendlyError(e)), Toast.LENGTH_LONG).show()
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                binding.btnCreateGroup.isEnabled = true
                binding.tvStatus.text = ""
                // A1-6: the admin sees WHO will receive the folder before anything is created.
                val msg = buildString {
                    if (resolved.isNotEmpty()) {
                        append(getString(R.string.create_members_found))
                        resolved.values.forEach { m ->
                            append("\n• ").append(listOf(m.label, m.unique, m.uid).filter { it.isNotBlank() }.distinct().joinToString(" · "))
                        }
                    }
                    if (unresolved.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append(getString(R.string.create_members_missing))
                        unresolved.forEach { append("\n• ").append(it) }
                    }
                }
                androidx.appcompat.app.AlertDialog.Builder(this@HomeActivity)
                    .setTitle(R.string.create_members_title)
                    .setMessage(msg)
                    .setPositiveButton(R.string.create_members_ok) { _, _ -> performCreateGroup(creds, name, resolved.keys.toList(), resolved) }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    private fun performCreateGroup(
        creds: MurenaClient.AppCredentials,
        name: String,
        memberEmails: List<String>,
        resolved: Map<String, WebDavClient.AccountSuggestion>,
    ) {
        val retentionDays = SecureStore.loadUserRetentionDays(this)
        binding.btnCreateGroup.isEnabled = false
        SecureStore.savePendingGroupCreation(this, name)
        renderGroups()
        binding.tvStatus.text = getString(R.string.creating_group_wait, name)

        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.fresh() // A0-5: never the active group's engine
                val memberId = GroupRepository.newId() // A1-12: fresh pseudonym per group, not the device id
                val server = MurenaClient.normalizeServerUrl(creds.server)
                val base = dav.findAccountBase(server, DavCredentials.Account(creds.loginName, creds.appPassword))
                val session = GroupRepository(dav, engine).createGroup(
                    server = server,
                    account = DavCredentials.Account(creds.loginName, creds.appPassword),
                    webdavBase = base,
                    groupName = name,
                    retentionDays = retentionDays,
                    memberId = memberId,
                )
                MlsEngines.register(engine) // A0-5: before the session becomes active
                SecureStore.saveGroupSession(this@HomeActivity, session)
                // The creator chose to create the group: sharing with it is on (switchable in the group screen).
                SecureStore.setGroupSharingEnabled(this@HomeActivity, session.groupId, true)
                    SecureStore.addGroupSession(this@HomeActivity, session)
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
                            io.github.vipemee.hopmap.mls.MemberInfo(memberId, null, GroupRole.ADMIN.name, GroupRepository.isoNow()),
                        ),
                    ).toJson(),
                )
                val account = DavCredentials.Account(creds.loginName, creds.appPassword)
                val repo = GroupRepository(dav, engine)
                // One e-mail per invitee: each link carries that invitee's own join secret (A1-4).
                var invited = 0
                var inviteFailures = 0
                for (input in memberEmails) {
                    try {
                        val uid = resolved[input]?.uid
                        if (uid == null) {
                            LogFile.log(TAG, "no Murena account match for an invited member — skipped")
                        } else {
                            SecureStore.addExpectedMemberEmail(this@HomeActivity, session.groupId, uid)
                            val joinSecret = io.github.vipemee.hopmap.mls.JoinAuth.newSecret()
                            SecureStore.saveInviteSecret(this@HomeActivity, GroupRepository.memberHash(session.groupId, uid), joinSecret)
                            // In-app invitation (share note, or invite file for this account's other device).
                            val serverLink = GroupRepository.serverSideInvite(session.groupId, joinSecret, creds.loginName)
                            if (GroupRepository.isOwnAccount(uid, creds.loginName)) {
                                repo.publishOwnDeviceInvite(session, account, serverLink)
                            } else {
                                val share = repo.addMemberByEmail(session, creds.server, account, uid, note = serverLink)
                                if (share.id > 0) SecureStore.saveExpectedMemberShare(this@HomeActivity, session.groupId, uid, share.id)
                            }
                            invited++
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "invitation failed: ${e.message}")
                        inviteFailures++
                    }
                }
                LogFile.log(TAG, "group ${session.groupId.take(8)} created, session persisted (${memberEmails.size} member(s) invited)")
                SecureStore.clearPendingGroupCreation(this@HomeActivity)
                withContext(Dispatchers.Main) {
                    renderGroups()
                    Toast.makeText(this@HomeActivity, getString(R.string.group_created_ok, name), Toast.LENGTH_SHORT).show()
                    if (invited > 0) Toast.makeText(this@HomeActivity, getString(R.string.invites_delivered, invited), Toast.LENGTH_LONG).show()
                    if (inviteFailures > 0) Toast.makeText(this@HomeActivity, getString(R.string.invites_failed, inviteFailures), Toast.LENGTH_LONG).show()
                    openMap()
                }
            } catch (e: MlsEngineUnavailableException) {
                LogFile.log(TAG, "createGroup: MLS engine unavailable")
                withContext(Dispatchers.Main) {
                    SecureStore.clearPendingGroupCreation(this@HomeActivity)
                    renderGroups()
                    binding.tvStatus.text = getString(R.string.group_created_failed, "MLS engine unavailable: ${e.message}")
                    Toast.makeText(this@HomeActivity, getString(R.string.group_created_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "createGroup error: ${e.message}")
                withContext(Dispatchers.Main) {
                    // Failure: the group is not kept in the list.
                    SecureStore.clearPendingGroupCreation(this@HomeActivity)
                    renderGroups()
                    binding.tvStatus.text = getString(R.string.group_created_failed, e.message ?: "")
                    Toast.makeText(this@HomeActivity, getString(R.string.group_created_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            } finally {
                withContext(Dispatchers.Main) { binding.btnCreateGroup.isEnabled = true }
            }
        }
    }

    /**
     * Joins a group after the user tapped Accept on the invitation dialog (hopmap://join#...
     * link received by e-mail). Requires a Murena account: members must be able to read the
     * group folder anyway, and the account email is hashed (sha256) to name the KeyPackage
     * so the admin can verify the joiner against an expected email.
     */
    private fun joinGroup(link: String) {
        val invite = InviteLink.parse(link)
        if (invite == null) {
            Toast.makeText(this, "Invalid invite link (expected: hopmap://join#…)", Toast.LENGTH_LONG).show()
            return
        }
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, R.string.join_requires_account, Toast.LENGTH_LONG).show()
            return
        }
        // Guard: don't join your own group (the admin is already a member).
        SecureStore.loadGroupSession(this)?.let { current ->
            if (current.groupId == invite.groupId) {
                Toast.makeText(this, "You are already a member of this group (${current.role}).", Toast.LENGTH_LONG).show()
                return
            }
        }
        binding.tvStatus.text = "Joining via the invitation link…"
        uiScope.launch(Dispatchers.IO) {
            var engine: MlsEngine? = null
            try {
                engine = MlsEngines.fresh() // A0-5: never the active group's engine
                val memberId = SecureStore.groupMemberId(this@HomeActivity, invite.groupId) // A1-12
                val account = DavCredentials.Account(creds.loginName, creds.appPassword)
                val base = dav.findAccountBase(creds.server, account)
                val session = GroupRepository(dav, engine).joinGroup(invite, memberId, creds.loginName, account, creds.server, base, SecureStore.loadUserRetentionDays(this@HomeActivity))
                MlsEngines.register(engine) // A0-5: before the session becomes active
                SecureStore.saveGroupSession(this@HomeActivity, session)
                    SecureStore.addGroupSession(this@HomeActivity, session)
                LogFile.log(TAG, "group ${session.groupId.take(8)} joined (member), session persisted")
                io.github.vipemee.hopmap.sync.GroupSync.publishLastKnownNow(this@HomeActivity, dav, engine, session)
                GroupRepository(dav, engine).deleteOwnDeviceInvite(base, session.groupId, account) // invitation used
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@HomeActivity, "Group « ${session.groupName} » joined", Toast.LENGTH_SHORT).show()
                    askGroupSharingThenOpenMap(session)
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
                    startPendingJoinWatch()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "joinGroup error: ${e.message}")
                withContext(Dispatchers.Main) {
                    invite.groupId.lowercase().let { dismissedInvites += it }
                    binding.tvStatus.text = "Join error: ${e.message}"
                }
            }
        }
    }
}
