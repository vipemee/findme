package io.github.vipemee.hopmap.mls

import io.github.vipemee.hopmap.auth.MurenaClient
import io.github.vipemee.hopmap.util.LogFile
import io.github.vipemee.hopmap.webdav.DavCredentials
import io.github.vipemee.hopmap.webdav.WebDavClient
import java.io.IOException
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * WebDAV tree of the group (docs/BACKEND-WEBDAV.md §2):
 *
 * ```
 * HopMap/<groupId>/
 * ├── config.bin                    encrypted config (MLS application message)
 * ├── keypackages/<sha256(email)>.bin  member's MLS KeyPackage (name = email correlation hash)
 * ├── mls/<timestamp>-<rand>.bin    relayed opaque MLS messages: Welcome / Commit / Proposal
 * ├── pos/<memberId>.bin            current position (encrypted MLS message, rewritten at each send)
 * ```
 * (No hist/ in the shared folder — ADR 15 revised: only the latest position is shared;
 * each member's full trace is in their private HopMap/solo/.)
 *
 * Access control: the folder is shared ONLY to the Murena accounts of the declared members
 * (OCS shareType=0, no public link) — the server binds each writer to an account, and the
 * KeyPackage filename (sha256 of that account's e-mail) lets the admin verify the joiner.
 *
 * Golden rule: every content written via [put] is a blob encrypted by [MlsEngine] —
 * the server (Murena) can read nothing. The identifiers (<groupId>, <memberId>) are
 * random (128-bit hex): file names leak nothing.
 */
class GroupRepository(
    private val dav: WebDavClient,
    private val engine: MlsEngine,
) {

    companion object {
        private const val TAG = "GroupRepository"
        const val ROOT_FOLDER = "HopMap"

        /**
         * Decrypts config.bin and checks who wrote it (A1-3): only the group creator writes the
         * config, so the MLS sender must be `createdBy`, and `createdBy` must not differ from the
         * one we already know ([knownCreator], from the locally cached config). Any member can
         * overwrite the file on WebDAV; this refuses a config rewritten by someone else.
         */
        fun decryptConfig(engine: MlsEngine, blob: ByteArray, knownCreator: String?): GroupConfig {
            val dec = engine.decryptWithSender(blob)
            val config = GroupConfig.fromJson(String(dec.content, Charsets.UTF_8))
            if (knownCreator != null && !config.createdBy.equals(knownCreator, ignoreCase = true)) {
                throw SecurityException("group config refused: the creator changed")
            }
            if (dec.senderId == null || !dec.senderId.equals(config.createdBy, ignoreCase = true)) {
                throw SecurityException("group config refused: not written by the group creator")
            }
            return config
        }

        /**
         * True when [input] designates the signed-in account itself (a second device of the same
         * Murena account): equal to the login, or the login's local part when the login has no "@".
         */
        fun isOwnAccount(input: String, ownLogin: String): Boolean {
            val i = input.trim().lowercase()
            val l = ownLogin.trim().lowercase()
            if (i.isEmpty() || l.isEmpty()) return false
            return i == l || ('@' !in l && i.substringBefore('@') == l)
        }

        /**
         * A1-12: hash of an account login SALTED with the group id. Names KeyPackage files and
         * keys the admin's expected-member records, and stamps `_login_hash` on positions. A
         * bare sha256(login) is the same in every group and can be brute-forced from a list of
         * logins; this one only links an account within one group.
         */
        fun memberHash(groupId: String, login: String): String {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update("HopMap-member-v1".toByteArray(Charsets.US_ASCII))
            md.update(0)
            md.update(groupId.lowercase().toByteArray(Charsets.US_ASCII))
            md.update(0)
            return md.digest(login.trim().lowercase().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        }

        /** permissions=15: read 1 + update 2 + create 4 + delete 8 (editable user share). */
        const val SHARE_PERMISSIONS = 15

        /** Random 128-bit identifier (hex). */
        fun newId(): String {
            val b = ByteArray(16)
            SecureRandom().nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        fun isoNow(): String {
            val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            sdf.timeZone = TimeZone.getTimeZone("UTC")
            return sdf.format(Date())
        }

        /** URL of the group root folder in the resolved WebDAV base (no double slash). */
        fun groupBase(webdavBase: String, groupId: String): String =
            webdavBase.trimEnd('/') + "/$ROOT_FOLDER/$groupId"

        /** Invitation link stored server-side for one invitee (no group name: it stays encrypted). */
        fun serverSideInvite(groupId: String, joinSecret: String, inviter: String): String =
            InviteLink.build(groupId, server = null, joinSecret = joinSecret, inviter = inviter, groupName = null)

        /** URL of the HopMap/ root folder in the resolved WebDAV base. */
        fun rootBase(webdavBase: String): String =
            webdavBase.trimEnd('/') + "/$ROOT_FOLDER"
    }

    /**
     * Creates a group (admin, Murena account) — flow docs/BACKEND-WEBDAV.md §3 "Create a group":
     * 1. local MLS group (epoch 0) via the engine — BEFORE any server-side write, so as never
     *    to create a folder usable without encryption;
     * 2. MKCOL of the tree;
     * 3. config.bin (MLS-encrypted) written;
     * 4. NO public share: the folder is afterwards shared only to the Murena accounts of the
     *    members added by e-mail (OCS shareType=0 — see [addMemberByEmail]). The invite link
     *    hopmap://join#server=...&group=... carries no credential.
     */
    @Throws(Exception::class)
    fun createGroup(
        server: String,
        account: DavCredentials.Account,
        webdavBase: String,
        groupName: String,
        retentionDays: Int,
        memberId: String,
    ): GroupSession {
        val groupId = newId()

        // 1. Local MLS first: if the engine is not plugged in, nothing is touched server-side.
        val created = engine.createGroup(groupId, memberId)

        // 2. WebDAV tree — MKCOL requires the parent to exist: create HopMap/ first.
        val base = groupBase(webdavBase, groupId)
        dav.mkcol(rootBase(webdavBase), account) // 405 = already exists
        dav.mkcol(base, account)
        dav.mkcol("$base/keypackages", account)
        dav.mkcol("$base/mls", account)
        dav.mkcol("$base/pos", account)
        // No hist/ in the shared folder (ADR 15 revised): only the latest position is
        // published there; the full trace lives in each member's private HopMap/solo/.

        // 3. encrypted config + public KeyPackage
        val now = isoNow()
        val config = GroupConfig(
            groupId = groupId,
            name = groupName,
            retentionDays = retentionDays,
            createdBy = memberId,
            createdAt = now,
            members = listOf(MemberInfo(memberId, null, GroupRole.ADMIN.name, now)),
        )
        dav.put("$base/config.bin", engine.encryptApplicationMessage(config.toJson().toByteArray(Charsets.UTF_8)), account)
        // The creator is already a member (in config.bin + MLS state) — its KeyPackage is NOT
        // published to keypackages/, otherwise it would show up as a pending join request.
        LogFile.log(TAG, "group ${groupId.take(8)} created on WebDAV (config.bin)")

        // 4. Invite link WITHOUT credential: members join with their own Murena account
        // (the folder is shared to each declared e-mail — see addMemberByEmail).
        val invite = InviteLink.build(groupId, server)
        LogFile.log(TAG, "invite link (no credential) -> hopmap://join#server=…&group=…")

        return GroupSession(
            server = server,
            groupId = groupId,
            groupName = groupName,
            memberId = memberId,
            role = GroupRole.ADMIN,
            davMode = DavMode.ACCOUNT,
            webdavBase = base,
            publicToken = null,
            publicPassword = null,
            retentionDays = retentionDays,
            inviteLink = invite,
        )
    }

    /**
     * Resolves a free-text identifier (e-mail or login) entered by the admin to an existing
     * Murena account uid, via the server's share autocomplete. Returns null if no account
     * matches — the OCS share API would reject it with 404 "valid account".
     */
    @Throws(Exception::class)
    fun resolveAccountUid(server: String, account: DavCredentials.Account, query: String): String? =
        resolveAccount(server, account, query, allowSingleSuggestion = false)?.uid

    /**
     * A1-6: EXACT match on the uid, the e-mail (shareWithDisplayNameUnique) or the full display
     * label — a substring / "first suggestion" match let "bob" resolve to "bobby" and share the
     * group with a stranger. [allowSingleSuggestion]: when nothing matches exactly but the server
     * returned exactly ONE account, return it — only for callers that then make the admin
     * CONFIRM the displayed identity.
     */
    @Throws(Exception::class)
    fun resolveAccount(
        server: String,
        account: DavCredentials.Account,
        query: String,
        allowSingleSuggestion: Boolean,
    ): WebDavClient.AccountSuggestion? {
        val lookup = lookupAccounts(server, account, query, retryOnLocalPart = allowSingleSuggestion)
        if (lookup.exact != null) return lookup.exact
        if (allowSingleSuggestion && lookup.candidates.size == 1) return lookup.candidates[0]
        return null
    }

    /**
     * Result of an account lookup: [exact] is set when exactly one account matches the typed
     * text on uid / e-mail / full label; otherwise [candidates] holds what the server suggested
     * (possibly empty, possibly several — the admin then picks one).
     */
    data class AccountLookup(
        val exact: WebDavClient.AccountSuggestion?,
        val candidates: List<WebDavClient.AccountSuggestion>,
    )

    /** Network errors are NOT swallowed here: the caller tells "unreachable" from "no match". */
    @Throws(Exception::class)
    fun lookupAccounts(
        server: String,
        account: DavCredentials.Account,
        query: String,
        retryOnLocalPart: Boolean,
    ): AccountLookup {
        val q = query.trim()
        var matches = dav.autocompleteAccounts(server, account, q).distinctBy { it.uid }
        // The server's account search often does not index e-mail addresses: retry on the part
        // before "@" (the login). The admin confirms the resulting identity.
        if (matches.isEmpty() && '@' in q && retryOnLocalPart) {
            val local = q.substringBefore('@')
            if (local.length >= 2) {
                matches = dav.autocompleteAccounts(server, account, local).distinctBy { it.uid }
            }
        }
        // No identities in the log (A1-10): only how many suggestions came back.
        LogFile.log(TAG, "lookupAccounts: ${matches.size} suggestion(s)")
        val exact = matches.filter {
            it.uid.equals(q, ignoreCase = true) ||
                it.unique.trim().equals(q, ignoreCase = true) ||
                it.label.trim().equals(q, ignoreCase = true)
        }
        return AccountLookup(exact.singleOrNull(), matches)
    }

    /**
     * Admin: adds a member — creates a USER share (OCS shareType=0) of the group folder to
     * that Murena account (login = uid). From then on, the SERVER guarantees that only the
     * owner of this account can write in the group folder: the joiner's KeyPackage (filed under
     * sha256(their login)) is therefore really bound to the declared member — the sha256 check
     * in [processJoinRequests] becomes a true correlation, not a self-declaration.
     */
    @Throws(Exception::class)
    fun addMemberByEmail(
        session: GroupSession,
        server: String,
        account: DavCredentials.Account,
        login: String,
        note: String? = null,
    ): WebDavClient.OcsShare {
        val share = dav.createUserShare(
            serverUrl = server,
            account = account,
            path = "/$ROOT_FOLDER/${session.groupId}",
            shareWith = login,
            permissions = SHARE_PERMISSIONS,
            note = note,
        )
        LogFile.log(TAG, "group folder shared (user share, id=${share.id})")
        return share
    }

    // ── In-app invitations ────────────────────────────────────────────────────────────────
    // The invitation reaches the invitee through the server, so no mail link has to be clicked:
    //  • another account: the invitation link is the NOTE of the folder share (only the
    //    recipient sees it);
    //  • the admin's own account (second phone): an invite file in /HopMap/invites/ of the
    //    account's own tree (never shared with anyone).
    // The link carries the inviter and the per-invitee join secret, but NOT the group name
    // (the name stays MLS-encrypted: the server must not learn it).

    private fun invitesFolder(accountBase: String) = rootBase(accountBase) + "/invites"

    /** Admin: publishes the invitation for the admin's OTHER device (same account). */
    @Throws(Exception::class)
    fun publishOwnDeviceInvite(session: GroupSession, account: DavCredentials.Account, link: String) {
        // The admin session's webdavBase is the group folder: <accountBase>/HopMap/<groupId>.
        val accountBase = session.webdavBase.trimEnd('/').removeSuffix("/$ROOT_FOLDER/${session.groupId}")
        dav.mkcol(rootBase(accountBase), account)
        dav.mkcol(invitesFolder(accountBase), account) // 405 = already exists
        dav.put("${invitesFolder(accountBase)}/${session.groupId}.txt", link.toByteArray(Charsets.UTF_8), account)
    }

    /** Best effort: the invitation was used (or refused), remove the invite file if any. */
    fun deleteOwnDeviceInvite(accountBase: String, groupId: String, account: DavCredentials.Account) {
        try {
            dav.delete("${invitesFolder(accountBase)}/$groupId.txt", account)
        } catch (e: Exception) {
            // not there: nothing to clean
        }
    }

    /**
     * Invitations waiting for THIS account: group folders shared to it with an invitation note,
     * plus the invite files left by this account's other device. Groups in [knownGroupIds]
     * (already joined, or join pending) are left out. Each link's inviter is the folder owner
     * as reported by the server, not what the note claims.
     */
    @Throws(Exception::class)
    fun findPendingInvites(
        server: String,
        account: DavCredentials.Account,
        accountBase: String,
        knownGroupIds: Set<String>,
    ): List<String> {
        val out = linkedMapOf<String, String>()
        for (s in dav.listSharesWithMe(server, account)) {
            val gid = s.path.replace("\\", "/").trimEnd('/').substringAfterLast('/').lowercase()
            if (gid in knownGroupIds || !s.path.contains("/$ROOT_FOLDER/")) continue
            val invite = InviteLink.parse(s.note.trim()) ?: continue
            if (!invite.groupId.equals(gid, ignoreCase = true) || invite.joinSecret == null) continue
            out[gid] = serverSideInvite(gid, invite.joinSecret, s.uidOwner)
        }
        val folder = invitesFolder(accountBase)
        val files = try {
            dav.list(folder, account).filter { it.href.endsWith(".txt") }
        } catch (e: Exception) {
            emptyList() // no invites folder yet
        }
        for (f in files) {
            try {
                val invite = InviteLink.parse(String(dav.get(f.href, account), Charsets.UTF_8).trim()) ?: continue
                val gid = invite.groupId.lowercase()
                if (gid in knownGroupIds || !f.href.endsWith("/$gid.txt") || invite.joinSecret == null) continue
                val code = dav.propfind(groupBase(accountBase, gid), account, 0)
                if (code == 404) {
                    // The group was deleted: its invitation is dead. Clean it, never offer it.
                    deleteOwnDeviceInvite(accountBase, gid, account)
                    continue
                }
                out.putIfAbsent(gid, serverSideInvite(gid, invite.joinSecret, account.login))
            } catch (e: Exception) {
                LogFile.log(TAG, "invite file ignored: ${LogFile.brief(e)}")
            }
        }
        return out.values.toList()
    }

    /**
     * Member: locates the group folder shared to THEIR account among the shares received
     * (OCS shared_with_me) and returns the mounted WebDAV root of the group in their own tree.
     * Throws if the admin has not (or not yet) shared the group to this account.
     */
    @Throws(Exception::class)
    fun resolveSharedGroupRoot(
        server: String,
        account: DavCredentials.Account,
        webdavBase: String,
        groupId: String,
    ): String {
        val shares = dav.listSharesWithMe(server, account)
        val expected = "/$ROOT_FOLDER/$groupId"
        val share = shares.firstOrNull { it.path.equals(expected, ignoreCase = true) }
            ?: shares.firstOrNull { it.path.replace("\\", "/").trimEnd('/').endsWith("/$groupId") }
        if (share == null) {
            // "My other device": the group was created by THIS account (second phone, same
            // Murena account). The folder is then in our own tree, not among received shares.
            val own = webdavBase.trimEnd('/') + expected
            val code = try { dav.propfind(own, account, 0) } catch (e: Exception) { -1 }
            if (code == 200 || code == 207) {
                LogFile.log(TAG, "group folder found in this account's own tree (other device)")
                return own
            }
            throw IOException(
                "This group has not been shared with your Murena account yet — " +
                    "ask the admin to add your e-mail to the group."
            )
        }
        val mount = if (share.fileTarget.startsWith('/')) share.fileTarget else "/${share.fileTarget}"
        return webdavBase.trimEnd('/') + mount
    }

    /**
     * Joins a group after the member accepted an invitation (hopmap://join#server=…&group=…).
     * The member MUST be signed in with their Murena account: the group folder has been shared
     * to that account by the admin (OCS shareType=0), and the join uses the member's OWN
     * credentials on the mounted share — the server thus guarantees the joiner's identity.
     *
     * 1. locates the group folder among the shares received by this account ([resolveSharedGroupRoot]);
     * 2. publishes its MLS KeyPackage in keypackages/<sha256(account email)>.bin;
     * 3. waits for the admin's Welcome relayed in mls/ and joins the group;
     * 4. reads config.bin (MLS-encrypted) for the group name and retention.
     */
    @Throws(Exception::class)
    fun joinGroup(
        invite: InviteLink.Invite,
        memberId: String,
        accountEmail: String,
        account: DavCredentials.Account,
        server: String,
        webdavBase: String,
        fallbackRetentionDays: Int, // user setting: used only if config.bin cannot be read
        pollAttempts: Int = 12,
        pollIntervalMs: Long = 5000,
    ): GroupSession {
        val creds = account // own Murena account — the server enforces the e-mail ↔ account binding
        val root = resolveSharedGroupRoot(server, account, webdavBase, invite.groupId)

        // 1. Check access to the mounted share
        val code = dav.propfind(root, creds, 0)
        if (code == 401 || code == 403) {
            throw MurenaClient.AuthException("Access rejected — sign in again with your Murena account.")
        }
        if (code != 200 && code != 207) {
            throw IOException("Group folder unreachable (HTTP $code)")
        }

        // 2. KeyPackage published under sha256(account email) — the admin verifies the joiner
        //    by correlating this hash with the email they entered. BEFORE any waiting: if the
        //    MLS engine is not plugged in, we fail here, before writing anything server-side.
        val secret = invite.joinSecret
            ?: throw IOException("This invitation link is incomplete or from an older version: ask the group admin for a new one.")
        val keyPackage = engine.prepareJoin(memberId)
        val emailKey = memberHash(invite.groupId, accountEmail)
        // A1-4: authenticated with the secret only this invitee received, so no other member
        // can publish a request in our name.
        dav.put("$root/keypackages/$emailKey.bin", JoinAuth.seal(secret, invite.groupId, emailKey, keyPackage), creds)
        LogFile.log(TAG, "authenticated KeyPackage published in keypackages/, waiting for the admin's Welcome…")

        // 3. Waiting for the Welcome relayed in mls/ (polling — no push in MVP, ADR 14)
        var joined: ByteArray? = null
        outer@ for (i in 0 until pollAttempts) {
            Thread.sleep(pollIntervalMs)
            val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
            for (m in messages) {
                try {
                    val welcome = dav.get(m.href, creds)
                    joined = engine.joinGroup(welcome, expectedGroupId = invite.groupId)
                    LogFile.log(TAG, "Welcome received via mls/, group joined (epoch ${engine.epoch})")
                    break@outer
                } catch (e: Exception) {
                    // Commit/Proposal or Welcome meant for another member: ignored.
                    LogFile.log(TAG, "mls/ message ignored (${m.href.substringAfterLast('/')}): ${LogFile.brief(e)}")
                }
            }
        }
        if (joined == null) {
            throw JoinPendingException(
                "KeyPackage published, but no Welcome received after ${pollAttempts * pollIntervalMs / 1000} s. " +
                    "Ask the admin to open the app («Process join requests» button)."
            )
        }

        // 4. decrypted config.bin (current epoch) for name + retention
        val config = readJoinConfig(root, creds, invite.groupId, fallbackRetentionDays)

        return GroupSession(
            server = server,
            groupId = invite.groupId,
            groupName = config.name,
            memberId = memberId,
            role = GroupRole.MEMBER,
            davMode = DavMode.ACCOUNT, // own Murena account on the mounted share
            webdavBase = root,
            publicToken = null,
            publicPassword = null,
            retentionDays = config.retentionDays,
            inviteLink = InviteLink.build(invite.groupId, server),
        )
    }

    /**
     * Name + retention of the group, read from config.bin. config.bin only carries display
     * metadata: when it cannot be read (written at an epoch this member never had), the join
     * must NOT fail: the group opens with a placeholder name and the user's retention setting.
     */
    private fun readJoinConfig(root: String, creds: DavCredentials, groupId: String, fallbackRetentionDays: Int): GroupConfig =
        try {
            decryptConfig(engine, dav.get("$root/config.bin", creds), knownCreator = null)
        } catch (e: Exception) {
            LogFile.log(TAG, "config.bin unreadable after joining (${LogFile.brief(e)}) - placeholder group name used")
            GroupConfig(
                groupId = groupId, name = "Group " + groupId.take(8), retentionDays = fallbackRetentionDays,
                createdBy = "", createdAt = isoNow(),
            )
        }

    /**
     * Resumes a pending join request (KeyPackage already published, JoinPendingException
     * raised): scans mls/ for the admin's Welcome. Returns the full session if
     * the Welcome was found and processed, null otherwise (still pending).
     *
     * The join bundle (KeyPackage private keys) must be present in the engine:
     * the caller first restores the one persisted via SecureStore (MlsKmpEngine.importPendingBundle).
     */
    @Throws(Exception::class)
    fun tryCompletePendingJoin(
        invite: InviteLink.Invite,
        memberId: String,
        accountEmail: String? = null,
        account: DavCredentials.Account,
        server: String,
        webdavBase: String,
        fallbackRetentionDays: Int, // user setting: used only if config.bin cannot be read
    ): GroupSession? {

        val creds = account // own Murena account (see joinGroup)
        val root = resolveSharedGroupRoot(server, account, webdavBase, invite.groupId)

        val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
        // Diagnostic (no identities): why a pending join does not complete.
        LogFile.log(TAG, "pending join ${invite.groupId.take(8)}: ${messages.size} message(s) in mls/")
        for (m in messages) {
            try {
                val welcome = dav.get(m.href, creds)
                engine.joinGroup(welcome, expectedGroupId = invite.groupId)
                LogFile.log(TAG, "Welcome received via mls/, group joined (epoch ${engine.epoch})")
                // Our KeyPackage is no longer needed: delete it (permission 15 of the public link)
                // so the admin doesn't process it again as a new request.
                // Our KeyPackage is no longer needed: delete it (permission 15 of the public
                // link) so the admin doesn't process it again as a new request.
                if (accountEmail != null) {
                    try {
                        dav.delete("$root/keypackages/${memberHash(invite.groupId, accountEmail)}.bin", creds)
                    } catch (e: Exception) {
                        LogFile.log(TAG, "deletion of our KeyPackage ignored: ${LogFile.brief(e)}")
                    }
                }
                val config = readJoinConfig(root, creds, invite.groupId, fallbackRetentionDays)
                return GroupSession(
                    server = server,
                    groupId = invite.groupId,
                    groupName = config.name,
                    memberId = memberId,
                    role = GroupRole.MEMBER,
                    davMode = DavMode.ACCOUNT,
                    webdavBase = root,
                    publicToken = null,
                    publicPassword = null,
                    retentionDays = config.retentionDays,
                    inviteLink = InviteLink.build(invite.groupId, server),
                )
            } catch (e: Exception) {
                // Commit/Proposal or Welcome meant for another member: ignored.
                LogFile.log(TAG, "mls/ message ignored (${m.href.substringAfterLast('/')}): ${LogFile.brief(e)}")
            }
        }
        return null
    }

    /**
     * Admin: processes join requests — for each KeyPackage published in
     * keypackages/ (except their own), emits Welcome + Commit MLS relayed in mls/.
     * Returns the number of invites processed.
     */
    @Throws(Exception::class)
    /** Number of pending join requests (KeyPackages in keypackages/, excluding our own). */
    fun countPendingKeyPackages(session: GroupSession, account: DavCredentials.Account): Int {
        val root = session.webdavBase
        return dav.list("$root/keypackages", account)
            .count { !it.isCollection && it.href.endsWith(".bin") &&
                it.href.substringAfterLast('/').removeSuffix(".bin") != session.memberId }
    }

    /**
     * Pending join requests with email correlation: each KeyPackage is filed under
     * sha256(member email) so the admin can match it against the email they entered.
     * Returns (emailHash, matchedExpectedEmail) pairs.
     */
    fun listPendingRequests(session: GroupSession, account: DavCredentials.Account, expectedHashes: Set<String>): List<Pair<String, Boolean>> {
        val root = session.webdavBase
        return dav.list("$root/keypackages", account)
            .filter { !it.isCollection && it.href.endsWith(".bin") }
            .map { it.href.substringAfterLast('/').removeSuffix(".bin") }
            .filter { it != session.memberId }
            .map { it to expectedHashes.contains(it) }
    }

    /**
     * Processes only join requests whose KeyPackage hash matches an expected member email
     * (entered by the admin). Unmatched requests are left pending, never approved blindly.
     * Returns the number of approved requests + the (emailHash, memberId) pairs, so the caller
     * can later revoke the right OCS share when the member is excluded.
     */
    fun processJoinRequests(
        session: GroupSession,
        account: DavCredentials.Account,
        expectedHashes: Set<String>,
        inviteSecrets: Map<String, String>,
    ): ProcessJoinResult {
        val root = session.webdavBase
        val entries = dav.list("$root/keypackages", account)
        val added = mutableListOf<Pair<String, String?>>()
        for (e in entries) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val kpMember = e.href.substringAfterLast('/').removeSuffix(".bin")
            if (kpMember == session.memberId) {
                // Legacy: the creator's own KeyPackage used to be published at creation.
                // It is not a join request — remove it.
                runCatching { dav.delete(e.href, account) }
                continue
            }
            if (kpMember !in expectedHashes) {
                LogFile.log(TAG, "KeyPackage ${kpMember.take(8)}… not matching any expected member — left pending")
                continue
            }
            val secret = inviteSecrets[kpMember]
            if (secret == null) {
                LogFile.log(TAG, "KeyPackage ${kpMember.take(8)}… has no invitation secret on this device — left pending (re-invite)")
                continue
            }
            try {
                val keyPackage = JoinAuth.open(secret, session.groupId, kpMember, dav.get(e.href, account))
                if (keyPackage == null) {
                    // Not written with this invitee's secret: another member (or the server) tried
                    // to join in their name. Never approved; left for the admin to see.
                    LogFile.log(TAG, "join request ${kpMember.take(8)}… REFUSED: not authenticated by the invitation secret")
                    continue
                }
                // config.bin was encrypted at an older epoch the newcomer never had: read it NOW
                // (before the epoch changes) to re-encrypt it for the new epoch below.
                val configBefore = runCatching { decryptConfig(engine, dav.get("$root/config.bin", account), knownCreator = null) }
                    .onFailure { LogFile.log(TAG, "config.bin not readable, it will not be refreshed: ${LogFile.brief(it)}") }
                    .getOrNull()
                val before = engine.memberIds().toSet()
                val result = engine.addMember(keyPackage)
                val newMember = engine.memberIds().firstOrNull { it !in before }
                val stamp = isoNow().replace(":", "-") + "-" + newId().take(8)
                dav.put("$root/mls/w-$stamp.bin", result.welcome, account)
                dav.put("$root/mls/c-$stamp.bin", result.commit, account)
                if (configBefore != null) {
                    // Re-encrypted at the NEW epoch so the newcomer can read the group name.
                    dav.put("$root/config.bin", engine.encryptApplicationMessage(configBefore.toJson().toByteArray(Charsets.UTF_8)), account)
                }
                added.add(kpMember to newMember)
                LogFile.log(TAG, "Welcome + Commit emitted for member $kpMember (memberId ${newMember?.take(8)}…)")
            } catch (ex: Exception) {
                LogFile.log(TAG, "KeyPackage of ${kpMember.take(8)}… ignored: ${LogFile.brief(ex)}")
            }
        }
        return ProcessJoinResult(added.size, added)
    }

    /**
     * Excludes a member (admin, ADR 13): removal Commit MLS → new epoch, the excluded member can
     * no longer decrypt anything, relayed in mls/; DELETE of its files (pos/, keypackages/,
     * hist/<day>/); AND revocation of its OCS user share ([revokeShareId]) so the member loses
     * WebDAV access to the group folder entirely (the server then refuses any request from them).
     */
    @Throws(Exception::class)
    fun removeMember(
        session: GroupSession,
        account: DavCredentials.Account,
        server: String,
        memberId: String,
        revokeShareId: Long? = null,
    ) {
        val root = session.webdavBase
        val commit = engine.removeMember(memberId)
        val stamp = isoNow().replace(":", "-") + "-" + newId().take(8)
        dav.put("$root/mls/c-$stamp.bin", commit, account)
        dav.delete("$root/pos/$memberId.bin", account)
        dav.delete("$root/keypackages/$memberId.bin", account)
        for (day in dav.list("$root/hist", account)) {
            if (!day.isCollection) continue
            dav.delete("${day.href.trimEnd('/')}/$memberId.bin", account) // 404 acceptable
        }
        if (revokeShareId != null) {
            dav.deleteShare(server, account, revokeShareId)
            LogFile.log(TAG, "OCS share $revokeShareId revoked (folder access removed)")
        }
        LogFile.log(TAG, "member ${memberId.take(8)}… excluded (MLS commit + DELETE of files + share revoked)")
    }

    /** Admin: deletes the whole group folder (recursive WebDAV DELETE) — the group is gone for everyone. */
    fun deleteGroup(session: GroupSession, account: DavCredentials.Account) {
        dav.delete(session.webdavBase, account)
        // The invite file for this account's other device would otherwise outlive the group.
        deleteOwnDeviceInvite(session.webdavBase.trimEnd('/').removeSuffix("/$ROOT_FOLDER/${session.groupId}"), session.groupId, account)
        LogFile.log(TAG, "group ${session.groupId.take(8)}… deleted (folder removed)")
    }

    /** Member: leaves the group — removes own shared files; local session is cleared by the caller. */
    fun leaveGroup(session: GroupSession, account: DavCredentials.Account) {
        val root = session.webdavBase
        val memberId = session.memberId
        runCatching { dav.delete("$root/pos/$memberId.bin", account) }
        runCatching { dav.delete("$root/keypackages/$memberId.bin", account) }
        LogFile.log(TAG, "left group ${session.groupId.take(8)}… (own files removed)")
    }
}

/** KeyPackage published but Welcome not yet received (the admin has not opened the app yet). */
class JoinPendingException(message: String) : Exception(message)

/** Result of [GroupRepository.processJoinRequests]: count + (emailHash, memberId) of each approved join. */
data class ProcessJoinResult(val count: Int, val added: List<Pair<String, String?>>)
