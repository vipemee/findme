package org.findme.app.mls

import org.findme.app.auth.MurenaClient
import org.findme.app.util.LogFile
import org.findme.app.webdav.DavCredentials
import org.findme.app.webdav.WebDavClient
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
 * FindMe/<groupId>/
 * ├── config.bin                    encrypted config (MLS application message)
 * ├── keypackages/<memberId>.bin    member's MLS KeyPackage (public by design)
 * ├── mls/<timestamp>-<rand>.bin    relayed opaque MLS messages: Welcome / Commit / Proposal
 * ├── pos/<memberId>.bin            current position (encrypted MLS message, rewritten at each send)
 * └── hist/YYYY-MM-DD/<memberId>.bin  day's history (rewritten)
 * ```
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
        const val ROOT_FOLDER = "FindMe"

        /** permissions=15: read 1 + update 2 + create 4 + delete 8 (editable public link). */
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

        /** URL of the FindMe/ root folder in the resolved WebDAV base. */
        fun rootBase(webdavBase: String): String =
            webdavBase.trimEnd('/') + "/$ROOT_FOLDER"
    }

    /**
     * Creates a group (admin, Murena account) — flow docs/BACKEND-WEBDAV.md §3 "Create a group":
     * 1. local MLS group (epoch 0) via the engine — BEFORE any server-side write, so as never
     *    to create a folder usable without encryption;
     * 2. MKCOL of the tree;
     * 3. config.bin (MLS-encrypted) + creator's KeyPackage published;
     * 4. editable public share (OCS shareType=3, permissions=15) → token of the
     *    invite link findme://join#...
     */
    @Throws(Exception::class)
    fun createGroup(
        server: String,
        account: DavCredentials.Account,
        webdavBase: String,
        groupName: String,
        retentionDays: Int,
        memberId: String,
        sharePassword: String? = null,
    ): GroupSession {
        val groupId = newId()

        // 1. Local MLS first: if the engine is not plugged in, nothing is touched server-side.
        val created = engine.createGroup(groupId, memberId)

        // 2. WebDAV tree — MKCOL requires the parent to exist: create FindMe/ first.
        val base = groupBase(webdavBase, groupId)
        dav.mkcol(rootBase(webdavBase), account) // 405 = already exists
        dav.mkcol(base, account)
        dav.mkcol("$base/keypackages", account)
        dav.mkcol("$base/mls", account)
        dav.mkcol("$base/pos", account)
        dav.mkcol("$base/hist", account)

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
        dav.put("$base/keypackages/$memberId.bin", created.keyPackage, account)
        LogFile.log(TAG, "group $groupId created on WebDAV (config.bin + keypackage)")

        // 4. Editable public share → invite link
        val share = dav.createPublicShare(
            serverUrl = server,
            account = account,
            path = "/$ROOT_FOLDER/$groupId",
            permissions = SHARE_PERMISSIONS,
            password = sharePassword,
        )
        val invite = InviteLink.build(server, share.token, groupId, sharePassword)
        LogFile.log(TAG, "public share created (token received) -> invite findme://join")

        return GroupSession(
            server = server,
            groupId = groupId,
            groupName = groupName,
            memberId = memberId,
            role = GroupRole.ADMIN,
            davMode = DavMode.ACCOUNT,
            webdavBase = base,
            publicToken = share.token,
            publicPassword = sharePassword,
            retentionDays = retentionDays,
            inviteLink = invite,
        )
    }

    /**
     * Joins a group via a findme://join#... link (member, no account required — the token of the
     * public link serves as Basic Auth identifier on /public.php/webdav/, whose root IS the
     * group folder):
     * 1. checks access to the public link (PROPFIND Depth:0),
     * 2. publishes its MLS KeyPackage in keypackages/<memberId>.bin (public by design),
     * 3. waits for the admin's Welcome relayed in mls/ and joins the group,
     * 4. reads config.bin (MLS-encrypted) for the group name and retention.
     */
    @Throws(Exception::class)
    fun joinGroup(
        invite: InviteLink.Invite,
        memberId: String,
        pollAttempts: Int = 12,
        pollIntervalMs: Long = 5000,
    ): GroupSession {
        val creds = DavCredentials.PublicLink(invite.token, invite.password)
        val root = dav.publicBase(invite.server).trimEnd('/') // share root = group folder

        // 1. Check access to the public link
        val code = dav.propfind(root, creds, 0)
        if (code == 401 || code == 403) {
            throw MurenaClient.AuthException("Public link rejected (invalid token, wrong password or revoked link?).")
        }
        if (code != 200 && code != 207) {
            throw IOException("Public link unreachable (HTTP $code)")
        }

        // 2. KeyPackage published — BEFORE any waiting: if the MLS engine is not plugged in,
        //    we fail here, before writing anything server-side.
        val keyPackage = engine.prepareJoin(memberId)
        dav.put("$root/keypackages/$memberId.bin", keyPackage, creds)
        LogFile.log(TAG, "KeyPackage published in keypackages/, waiting for the admin's Welcome…")

        // 3. Waiting for the Welcome relayed in mls/ (polling — no push in MVP, ADR 14)
        var joined: ByteArray? = null
        outer@ for (i in 0 until pollAttempts) {
            Thread.sleep(pollIntervalMs)
            val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
            for (m in messages) {
                try {
                    val welcome = dav.get(m.href, creds)
                    joined = engine.joinGroup(welcome)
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
        val config = GroupConfig.fromJson(String(engine.decryptApplicationMessage(configBlob), Charsets.UTF_8))

        return GroupSession(
            server = invite.server,
            groupId = invite.groupId,
            groupName = config.name,
            memberId = memberId,
            role = GroupRole.MEMBER,
            davMode = DavMode.PUBLIC_LINK,
            webdavBase = root, // public share root = group folder
            publicToken = invite.token,
            publicPassword = invite.password,
            retentionDays = config.retentionDays,
            inviteLink = InviteLink.build(invite.server, invite.token, invite.groupId, invite.password),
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
    ): GroupSession? {

        val creds = DavCredentials.PublicLink(invite.token, invite.password)
        val root = dav.publicBase(invite.server).trimEnd('/')

        val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
        for (m in messages) {
            try {
                val welcome = dav.get(m.href, creds)
                engine.joinGroup(welcome)
                LogFile.log(TAG, "Welcome received via mls/, group joined (epoch ${engine.epoch})")
                // Our KeyPackage is no longer needed: delete it (permission 15 of the public link)
                // so the admin doesn't process it again as a new request.
                try {
                    dav.delete("$root/keypackages/$memberId.bin", creds)
                } catch (e: Exception) {
                    LogFile.log(TAG, "deletion of our KeyPackage ignored: ${e.message}")
                }
                val configBlob = dav.get("$root/config.bin", creds)
                val config = GroupConfig.fromJson(String(engine.decryptApplicationMessage(configBlob), Charsets.UTF_8))
                return GroupSession(
                    server = invite.server,
                    groupId = invite.groupId,
                    groupName = config.name,
                    memberId = memberId,
                    role = GroupRole.MEMBER,
                    davMode = DavMode.PUBLIC_LINK,
                    webdavBase = root,
                    publicToken = invite.token,
                    publicPassword = invite.password,
                    retentionDays = config.retentionDays,
                    inviteLink = InviteLink.build(invite.server, invite.token, invite.groupId, invite.password),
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
    fun processJoinRequests(session: GroupSession, account: DavCredentials.Account): Int {
        val root = session.webdavBase
        val entries = dav.list("$root/keypackages", account)
        var count = 0
        for (e in entries) {
            if (e.isCollection || !e.href.endsWith(".bin")) continue
            val kpMember = e.href.substringAfterLast('/').removeSuffix(".bin")
            if (kpMember == session.memberId) continue
            try {
                val keyPackage = dav.get(e.href, account)
                val result = engine.addMember(keyPackage)
                val stamp = isoNow().replace(":", "-") + "-" + newId().take(8)
                dav.put("$root/mls/w-$stamp.bin", result.welcome, account)
                dav.put("$root/mls/c-$stamp.bin", result.commit, account)
                count++
                LogFile.log(TAG, "Welcome + Commit emitted for member $kpMember")
            } catch (ex: Exception) {
                LogFile.log(TAG, "KeyPackage of $kpMember ignored: ${ex.message}")
            }
        }
        return count
    }

    /**
     * Excludes a member (admin, ADR 13): removal Commit MLS → new epoch, the excluded member can
     * no longer decrypt anything (clean and immediate revocation, better than a "new key"),
     * relayed in mls/, then DELETE of its files (pos/, keypackages/, hist/<day>/ — permission 15
     * of the editable public link).
     */
    @Throws(Exception::class)
    fun removeMember(session: GroupSession, account: DavCredentials.Account, memberId: String) {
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
        LogFile.log(TAG, "member $memberId excluded (MLS commit + DELETE of files)")
    }
}

/** KeyPackage published but Welcome not yet received (the admin has not opened the app yet). */
class JoinPendingException(message: String) : Exception(message)
