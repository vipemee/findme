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
        val q = query.trim()
        val matches = dav.autocompleteAccounts(server, account, q).distinctBy { it.uid }
        // No identities in the log (A1-10): only how many suggestions came back.
        LogFile.log(TAG, "resolveAccount: ${matches.size} suggestion(s)")
        val exact = matches.filter {
            it.uid.equals(q, ignoreCase = true) ||
                it.unique.trim().equals(q, ignoreCase = true) ||
                it.label.trim().equals(q, ignoreCase = true)
        }
        if (exact.size == 1) return exact[0]
        if (exact.isEmpty() && allowSingleSuggestion && matches.size == 1) return matches[0]
        return null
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
    ): WebDavClient.OcsShare {
        val share = dav.createUserShare(
            serverUrl = server,
            account = account,
            path = "/$ROOT_FOLDER/${session.groupId}",
            shareWith = login,
            permissions = SHARE_PERMISSIONS,
        )
        LogFile.log(TAG, "group folder shared (user share, id=${share.id})")
        return share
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
            ?: throw IOException(
                "This group has not been shared with your Murena account yet — " +
                    "ask the admin to add your e-mail to the group."
            )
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
                    LogFile.log(TAG, "mls/ message ignored (${m.href.substringAfterLast('/')}): ${e.message}")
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
        val configBlob = dav.get("$root/config.bin", creds)
        val config = decryptConfig(engine, configBlob, knownCreator = null)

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
    ): GroupSession? {

        val creds = account // own Murena account (see joinGroup)
        val root = resolveSharedGroupRoot(server, account, webdavBase, invite.groupId)

        val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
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
                        LogFile.log(TAG, "deletion of our KeyPackage ignored: ${e.message}")
                    }
                }
                val configBlob = dav.get("$root/config.bin", creds)
                val config = decryptConfig(engine, configBlob, knownCreator = null)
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
                LogFile.log(TAG, "mls/ message ignored (${m.href.substringAfterLast('/')}): ${e.message}")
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
                val before = engine.memberIds().toSet()
                val result = engine.addMember(keyPackage)
                val newMember = engine.memberIds().firstOrNull { it !in before }
                val stamp = isoNow().replace(":", "-") + "-" + newId().take(8)
                dav.put("$root/mls/w-$stamp.bin", result.welcome, account)
                dav.put("$root/mls/c-$stamp.bin", result.commit, account)
                added.add(kpMember to newMember)
                LogFile.log(TAG, "Welcome + Commit emitted for member $kpMember (memberId ${newMember?.take(8)}…)")
            } catch (ex: Exception) {
                LogFile.log(TAG, "KeyPackage of ${kpMember.take(8)}… ignored: ${ex.message}")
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
