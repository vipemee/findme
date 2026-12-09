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
import io.github.vipemee.hopmap.auth.SecureStore
import io.github.vipemee.hopmap.databinding.ActivityGroupAdminBinding
import io.github.vipemee.hopmap.mls.GroupRepository
import io.github.vipemee.hopmap.mls.GroupRole
import io.github.vipemee.hopmap.mls.InviteLink
import io.github.vipemee.hopmap.mls.MlsEngineUnavailableException
import io.github.vipemee.hopmap.mls.MlsEngines
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.util.friendlyError
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient

/**
 * Group administration page — opened from the groups list (HomeActivity) after selecting a
 * group the user administers (ADMIN role). All actions here apply to that group only:
 * invite a member by e-mail (OCS user share + pre-filled mail), process join requests,
 * exclude a member (MLS + file deletion + share revocation), copy the invite link,
 * delete the group.
 */
class GroupAdminActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "GroupAdminActivity"
    }

    private lateinit var binding: ActivityGroupAdminBinding
    private val dav = WebDavClient()

    // While the third-party mail app (invitation composer) is in the foreground, the admin
    // actions are disabled; they are re-enabled in the activity-result callback.
    private var waitingForMail = false
    private val mailLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) {
        waitingForMail = false
        binding.btnAddMember.isEnabled = true
        binding.btnDeleteGroup.isEnabled = true
        binding.tvStatus.text = ""
        refreshExpectedEmails() // the share is done by now: update each invitee's status
        session()?.let { refreshJoinRequestsButton(it) } // restores the scan button state
    }

    // UI scope owned by the activity (equivalent of lifecycleScope, without the lifecycle-ktx dependency).
    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun session() = SecureStore.loadGroupSession(this)
        ?.takeIf { it.role == GroupRole.ADMIN }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LogFile.init(this)
        binding = ActivityGroupAdminBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val session = session()
        if (session == null) {
            Toast.makeText(this, R.string.admin_only, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        supportActionBar?.title = getString(R.string.section_admin)
        binding.tvAdminGroup.text = getString(
            R.string.admin_of_group,
            session.groupName.ifEmpty { session.groupId.take(8) },
        )

        binding.btnAddMember.setOnClickListener { addExpectedMember(session) }
        binding.btnScanKeyPackages.setOnClickListener { scanJoinRequests(session) }
        binding.btnDeleteGroup.setOnClickListener { confirmDeleteGroup(session) }

        loadMembers(session)
        refreshExpectedEmails()
        refreshJoinRequestsButton(session)
    }

    override fun onResume() {
        super.onResume()
        session()?.let { refreshJoinRequestsButton(it) }
    }

    /** Shows the group members — from the local config (fallback: encrypted config.bin). */
    private fun loadMembers(session: io.github.vipemee.hopmap.mls.GroupSession) {
        uiScope.launch(Dispatchers.IO) {
            try {
                // A4-2: the LIVE MLS membership (config.bin is only written at creation and was
                // never updated after approvals), named with the logins this phone invited.
                val ids = MlsEngines.forGroup(session.groupId).memberIds()
                val rows = ids.map { id ->
                    val label = when {
                        id.equals(session.memberId, ignoreCase = true) -> getString(R.string.member_you_admin)
                        else -> SecureStore.labelForMemberId(this@GroupAdminActivity, id)
                            ?: getString(R.string.member_unnamed, id.take(8))
                    }
                    Triple(id, label, !id.equals(session.memberId, ignoreCase = true))
                }
                withContext(Dispatchers.Main) {
                    val list = binding.llMembers
                    list.removeAllViews()
                    if (rows.isEmpty()) {
                        list.addView(android.widget.TextView(this@GroupAdminActivity).apply { text = getString(R.string.members_none) })
                    }
                    for ((id, label, removable) in rows) {
                        val row = android.widget.LinearLayout(this@GroupAdminActivity).apply {
                            orientation = android.widget.LinearLayout.HORIZONTAL
                            gravity = android.view.Gravity.CENTER_VERTICAL
                            minimumHeight = (48 * resources.displayMetrics.density).toInt()
                        }
                        row.addView(android.widget.TextView(this@GroupAdminActivity).apply {
                            text = label
                            textSize = 15f
                            layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        })
                        if (removable) {
                            row.addView(com.google.android.material.button.MaterialButton(
                                this@GroupAdminActivity, null, com.google.android.material.R.attr.borderlessButtonStyle,
                            ).apply {
                                text = getString(R.string.exclude_member)
                                contentDescription = getString(R.string.exclude_member_named, label)
                                setOnClickListener { confirmRemoveMember(session, id, label) }
                            })
                        }
                        list.addView(row)
                    }
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "loadMembers: ${e.message}")
            }
        }
    }

    /**
     * Admin: adds a member by their Murena login OR e-mail — the text is resolved to an
     * existing account uid via the server autocomplete (the share API only accepts a valid
     * uid). The group folder is then shared to that account (OCS shareType=0, so the server
     * binds the joiner to it) and only sha256(uid) is stored locally to verify the joiner's
     * KeyPackage. Finally the mail composer opens pre-filled with the hopmap://join#... link.
     */
    private fun addExpectedMember(session: io.github.vipemee.hopmap.mls.GroupSession) {
        val input = binding.etMemberEmail.text.toString().trim()
        if (input.isEmpty()) {
            Toast.makeText(this, R.string.member_email_hint, Toast.LENGTH_SHORT).show()
            return
        }
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, R.string.admin_only, Toast.LENGTH_SHORT).show()
            return
        }
        if (GroupRepository.isOwnAccount(input, creds.loginName)) {
            // Second device of the SAME Murena account: nothing to look up or share (the folder
            // is already in this account); the other phone joins with its own MLS key.
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.own_account_title)
                .setMessage(R.string.own_account_msg)
                .setPositiveButton(R.string.own_account_ok) { _, _ ->
                    val repo = GroupRepository(dav, MlsEngines.get())
                    val account = DavCredentials.Account(creds.loginName, creds.appPassword)
                    uiScope.launch(Dispatchers.IO) {
                        shareWithMember(session, creds, account, repo, creds.loginName, input, ownAccount = true)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return
        }
        setLookupBusy(true)
        uiScope.launch(Dispatchers.IO) {
            val repo = GroupRepository(dav, MlsEngines.get())
            val account = DavCredentials.Account(creds.loginName, creds.appPassword)
            val lookup = try {
                repo.lookupAccounts(creds.server, account, input, retryOnLocalPart = true)
            } catch (e: Exception) {
                LogFile.log(TAG, "lookupAccounts error: ${e.message}")
                withContext(Dispatchers.Main) {
                    setLookupBusy(false)
                    // Unreachable / session expired / server error: NOT "no such account".
                    Toast.makeText(
                        this@GroupAdminActivity,
                        getString(R.string.lookup_failed, friendlyError(e)),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return@launch
            }
            withContext(Dispatchers.Main) {
                setLookupBusy(false)
                val single = lookup.exact ?: lookup.candidates.singleOrNull()
                when {
                    single != null -> confirmShare(session, creds, account, repo, single, input)
                    lookup.candidates.isEmpty() -> Toast.makeText(
                        this@GroupAdminActivity, getString(R.string.share_no_account, input), Toast.LENGTH_LONG,
                    ).show()
                    else -> pickAccount(session, creds, account, repo, lookup.candidates, input)
                }
            }
        }
    }

    /** Disables the add button and shows progress while the account lookup runs. */
    private fun setLookupBusy(busy: Boolean) {
        binding.btnAddMember.isEnabled = !busy
        binding.tvStatus.text = if (busy) getString(R.string.lookup_in_progress) else ""
    }

    /** Several accounts match: the admin picks the right one (then still confirms it). */
    private fun pickAccount(
        session: io.github.vipemee.hopmap.mls.GroupSession,
        creds: io.github.vipemee.hopmap.auth.MurenaClient.AppCredentials,
        account: DavCredentials.Account,
        repo: GroupRepository,
        candidates: List<WebDavClient.AccountSuggestion>,
        input: String,
    ) {
        val items = candidates.map { describe(it) }.toTypedArray()
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(getString(R.string.share_pick_title, input))
            .setItems(items) { _, which -> confirmShare(session, creds, account, repo, candidates[which], input) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun describe(m: WebDavClient.AccountSuggestion): String =
        listOf(m.label, m.unique, m.uid).filter { it.isNotBlank() }.distinct().joinToString(" · ")

    /** A1-6: the admin confirms WHO receives the group folder before anything is shared. */
    private fun confirmShare(
        session: io.github.vipemee.hopmap.mls.GroupSession,
        creds: io.github.vipemee.hopmap.auth.MurenaClient.AppCredentials,
        account: DavCredentials.Account,
        repo: GroupRepository,
        match: WebDavClient.AccountSuggestion,
        input: String,
    ) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.share_confirm_title)
            .setMessage(getString(R.string.share_confirm_msg, describe(match)))
            .setPositiveButton(R.string.share_confirm_ok) { _, _ ->
                uiScope.launch(Dispatchers.IO) {
                    shareWithMember(session, creds, account, repo, match.uid, match.unique.takeIf { '@' in it } ?: input)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private suspend fun shareWithMember(
        session: io.github.vipemee.hopmap.mls.GroupSession,
        creds: io.github.vipemee.hopmap.auth.MurenaClient.AppCredentials,
        account: DavCredentials.Account,
        repo: GroupRepository,
        uid: String,
        input: String,
        ownAccount: Boolean = false,
    ) {
        run {
            SecureStore.addExpectedMemberEmail(this@GroupAdminActivity, session.groupId, uid) // hash of the uid
            // A1-4: one secret per invitee, only in this invitee's e-mail.
            val joinSecret = io.github.vipemee.hopmap.mls.JoinAuth.newSecret()
            SecureStore.saveInviteSecret(this@GroupAdminActivity, GroupRepository.memberHash(session.groupId, uid), joinSecret)
            withContext(Dispatchers.Main) {
                binding.etMemberEmail.text?.clear()
                refreshExpectedEmails()
            }
            // The invitation travels through the server: the folder share's note (other account)
            // or an invite file in this account's own tree (other device). Nothing to click.
            val serverLink = GroupRepository.serverSideInvite(session.groupId, joinSecret, creds.loginName)
            try {
                if (ownAccount) {
                    repo.publishOwnDeviceInvite(session, account, serverLink)
                    LogFile.log(TAG, "invitation published for this account's other device")
                } else {
                    val share = repo.addMemberByEmail(session, creds.server, account, uid, note = serverLink)
                    if (share.id > 0) SecureStore.saveExpectedMemberShare(this@GroupAdminActivity, session.groupId, uid, share.id)
                    LogFile.log(TAG, "group folder shared to an invitee")
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "invitation error: ${e.message}")
                withContext(Dispatchers.Main) {
                    refreshExpectedEmails()
                    Toast.makeText(this@GroupAdminActivity, getString(R.string.invite_failed, friendlyError(e)), Toast.LENGTH_LONG).show()
                }
                return
            }
            withContext(Dispatchers.Main) {
                refreshExpectedEmails()
                val groupName = session.groupName.ifEmpty { session.groupId.take(8) }
                val emailLink = InviteLink.build(
                    session.groupId, session.server,
                    joinSecret = joinSecret, inviter = creds.loginName,
                    groupName = session.groupName.ifEmpty { null },
                )
                androidx.appcompat.app.AlertDialog.Builder(this@GroupAdminActivity)
                    .setTitle(R.string.invite_sent_title)
                    .setMessage(getString(R.string.invite_sent_msg, input))
                    .setPositiveButton(R.string.invite_notify_email) { _, _ ->
                        sendInviteEmail(arrayOf(input), groupName, emailLink)
                    }
                    .setNegativeButton(R.string.invite_done, null)
                    .show()
            }
        }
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
            waitingForMail = true
            binding.btnAddMember.isEnabled = false
            binding.btnDeleteGroup.isEnabled = false
            binding.btnScanKeyPackages.isEnabled = false
            binding.tvStatus.text = getString(R.string.waiting_mail_app)
            mailLauncher.launch(Intent.createChooser(intent, getString(R.string.send_invitation)))
        } catch (e: Exception) {
            waitingForMail = false
            Toast.makeText(this, R.string.no_mail_app, Toast.LENGTH_LONG).show()
        }
    }

    /** Shows the expected member hashes (sha256 of the emails entered by the admin). */
    private fun refreshExpectedEmails() {
        val hashes = SecureStore.loadExpectedMemberEmails(this)
        val labels = SecureStore.loadMemberLabels(this)
        val joined = SecureStore.loadMemberIdsByEmailHash(this)
        val shares = SecureStore.loadExpectedMemberShares(this)
        // The own account (other device) needs no share: it is "waiting" as soon as invited.
        val ownHash = SecureStore.loadAccount(this)?.let { c ->
            session()?.let { GroupRepository.memberHash(it.groupId, c.loginName) }
        }
        binding.tvExpectedEmails.text = if (hashes.isEmpty()) {
            getString(R.string.expected_emails_title) + " —"
        } else {
            // One line per invitee: the name typed by the admin (local only) and where they stand.
            getString(R.string.expected_emails_title) + "\n" +
                hashes.sorted().joinToString("\n") { h ->
                    val status = getString(
                        when {
                            h in joined -> R.string.invitee_joined
                            h in shares || h == ownHash -> R.string.invitee_waiting
                            else -> R.string.invitee_not_shared
                        },
                    )
                    (labels[h] ?: (h.take(16) + "…")) + " — " + status
                }
        }
    }

    /** Enables "Process join requests" only when at least one KeyPackage is pending, and lists them. */
    private fun refreshJoinRequestsButton(session: io.github.vipemee.hopmap.mls.GroupSession) {
        val creds = SecureStore.loadAccount(this) ?: return
        uiScope.launch(Dispatchers.IO) {
            val account = DavCredentials.Account(creds.loginName, creds.appPassword)
            val repo = GroupRepository(dav, MlsEngines.get())
            val pending = try {
                repo.countPendingKeyPackages(session, account)
            } catch (e: Exception) {
                -1 // unknown: leave the button enabled
            }
            val requests = try {
                repo.listPendingRequests(session, account, SecureStore.loadExpectedMemberEmails(this@GroupAdminActivity))
            } catch (e: Exception) {
                emptyList()
            }
            withContext(Dispatchers.Main) {
                if (pending >= 0) binding.btnScanKeyPackages.isEnabled = pending > 0
                binding.tvPendingRequests.text = if (requests.isEmpty()) {
                    getString(R.string.pending_requests_title) + " —"
                } else {
                    getString(R.string.pending_requests_title) + "\n" + requests.joinToString("\n") { (hash, matched) ->
                        getString(
                            if (matched) R.string.pending_matched else R.string.pending_unknown,
                            hash.take(16),
                        )
                    }
                }
            }
        }
    }

    /** Admin: reads KeyPackages published in keypackages/ and emits Welcome/Commit into mls/. */
    private fun scanJoinRequests(session: io.github.vipemee.hopmap.mls.GroupSession) {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, "Sign in first (Account menu)", Toast.LENGTH_SHORT).show()
            return
        }
        binding.btnScanKeyPackages.isEnabled = false
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                val result = GroupRepository(dav, engine).processJoinRequests(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                    SecureStore.loadExpectedMemberEmails(this@GroupAdminActivity),
                    SecureStore.loadInviteSecrets(this@GroupAdminActivity),
                )
                // Record emailHash -> memberId so exclusion can revoke the right OCS share.
                for ((hash, memberId) in result.added) {
                    if (memberId != null) SecureStore.saveMemberIdForEmailHash(this@GroupAdminActivity, hash, memberId)
                    // One invitation = one join: the secret cannot be used again.
                    SecureStore.removeInviteSecret(this@GroupAdminActivity, hash)
                }
                if (result.count > 0) io.github.vipemee.hopmap.sync.GroupSync.publishLastKnownNow(this@GroupAdminActivity, dav, engine, session)
                withContext(Dispatchers.Main) {
                    refreshExpectedEmails()
                    binding.tvStatus.text = getString(R.string.join_requests_done, result.count)
                    Toast.makeText(this@GroupAdminActivity, getString(R.string.join_requests_done, result.count), Toast.LENGTH_SHORT).show()
                    loadMembers(session)
                    refreshJoinRequestsButton(session) // disable the button when nothing is pending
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

    /** Admin: excludes a member = removal Commit MLS (new epoch) + DELETE of their files + OCS share revoked. */
    private var removingMember = false

    /** A4-2: confirmation naming the member before an exclusion (which cannot be undone). */
    private fun confirmRemoveMember(session: io.github.vipemee.hopmap.mls.GroupSession, target: String, label: String) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.exclude_member)
            .setMessage(getString(R.string.exclude_member_confirm, label))
            .setPositiveButton(R.string.exclude_member) { _, _ -> removeMember(session, target) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun removeMember(session: io.github.vipemee.hopmap.mls.GroupSession, target: String) {
        val creds = SecureStore.loadAccount(this)
        if (creds == null) {
            Toast.makeText(this, R.string.admin_only, Toast.LENGTH_SHORT).show()
            return
        }
        if (removingMember) return
        removingMember = true
        // Find the OCS share created for this member (via emailHash -> memberId -> shareId).
        val emailHash = SecureStore.findEmailHashForMemberId(this, target)
        val shareId = emailHash?.let { SecureStore.loadExpectedMemberShares(this)[it] }
        uiScope.launch(Dispatchers.IO) {
            try {
                val engine = MlsEngines.get()
                GroupRepository(dav, engine).removeMember(
                    session,
                    DavCredentials.Account(creds.loginName, creds.appPassword),
                    creds.server,
                    target,
                    shareId,
                )
                if (emailHash != null) {
                    SecureStore.removeExpectedMemberEmailHash(this@GroupAdminActivity, emailHash)
                }
                withContext(Dispatchers.Main) {
                    binding.tvStatus.text = getString(R.string.member_excluded, target.take(8))
                    loadMembers(session)
                    refreshExpectedEmails()
                }
            } catch (e: Exception) {
                LogFile.log(TAG, "removeMember error: ${e.message}")
                withContext(Dispatchers.Main) { binding.tvStatus.text = "Error: ${e.message}" }
            } finally {
                withContext(Dispatchers.Main) { removingMember = false }
            }
        }
    }

    /** Admin: deletes the whole group folder on Murena, then clears the local session. */
    private fun confirmDeleteGroup(session: io.github.vipemee.hopmap.mls.GroupSession) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.delete_group)
            .setMessage(getString(R.string.delete_group_confirm, session.groupName.ifEmpty { session.groupId.take(8) }))
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val creds = SecureStore.loadAccount(this) ?: return@setPositiveButton
                uiScope.launch(Dispatchers.IO) {
                    try {
                        GroupRepository(dav, MlsEngines.forGroup(session.groupId)).deleteGroup(
                            session, DavCredentials.Account(creds.loginName, creds.appPassword),
                        )
                        SecureStore.clearGroupSession(this@GroupAdminActivity)
                        SecureStore.removeGroupSession(this@GroupAdminActivity, session.groupId)
                        io.github.vipemee.hopmap.mls.MlsEngines.forget(this@GroupAdminActivity, session.groupId) // A0-5
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@GroupAdminActivity, R.string.group_deleted, Toast.LENGTH_LONG).show()
                            finish()
                        }
                    } catch (e: Exception) {
                        LogFile.log(TAG, "deleteGroup error: ${e.message}")
                        withContext(Dispatchers.Main) { binding.tvStatus.text = "Error: ${e.message}" }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
