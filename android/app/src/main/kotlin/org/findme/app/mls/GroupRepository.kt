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
 * Arborescence WebDAV du groupe (docs/BACKEND-WEBDAV.md §2) :
 *
 * ```
 * FindMe/<groupId>/
 * ├── config.bin                    config chiffrée (message applicatif MLS)
 * ├── keypackages/<memberId>.bin    KeyPackage MLS du membre (publique par conception)
 * ├── mls/<timestamp>-<rand>.bin    messages MLS opaques relayés : Welcome / Commit / Proposal
 * ├── pos/<memberId>.bin            position courante (message MLS chiffré, réécrit à chaque envoi)
 * └── hist/YYYY-MM-DD/<memberId>.bin  historique du jour (réécrit)
 * ```
 *
 * Règle d'or : chaque contenu écrit via [put] est un blob chiffré par [MlsEngine] —
 * le serveur (Murena) ne peut rien lire. Les identifiants (<groupId>, <memberId>) sont
 * aléatoires (128 bits, hex) : les noms de fichiers ne divulguent rien.
 */
class GroupRepository(
    private val dav: WebDavClient,
    private val engine: MlsEngine,
) {

    companion object {
        private const val TAG = "GroupRepository"
        const val ROOT_FOLDER = "FindMe"

        /** permissions=15 : lecture 1 + mise à jour 2 + création 4 + suppression 8 (lien public éditable). */
        const val SHARE_PERMISSIONS = 15

        /** Identifiant aléatoire 128 bits (hex). */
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

        /** URL du dossier racine du groupe dans la base WebDAV résolue (sans double slash). */
        fun groupBase(webdavBase: String, groupId: String): String =
            webdavBase.trimEnd('/') + "/$ROOT_FOLDER/$groupId"

        /** URL du dossier racine FindMe/ dans la base WebDAV résolue. */
        fun rootBase(webdavBase: String): String =
            webdavBase.trimEnd('/') + "/$ROOT_FOLDER"
    }

    /**
     * Crée un groupe (admin, compte Murena) — flux docs/BACKEND-WEBDAV.md §3 « Créer un groupe » :
     * 1. groupe MLS local (epoch 0) via le moteur — AVANT toute écriture côté serveur, pour ne
     *    jamais créer de dossier utilisable sans chiffrement ;
     * 2. MKCOL de l'arborescence ;
     * 3. config.bin (chiffrée MLS) + KeyPackage du créateur publiée ;
     * 4. partage public éditable (OCS shareType=3, permissions=15) → token du lien
     *    d'invitation findme://join#...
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

        // 1. MLS local d'abord : si le moteur n'est pas branché, on ne touche à rien côté serveur.
        val created = engine.createGroup(groupId, memberId)

        // 2. Arborescence WebDAV — MKCOL exige que le parent existe : on crée FindMe/ d'abord.
        val base = groupBase(webdavBase, groupId)
        dav.mkcol(rootBase(webdavBase), account) // 405 = existe déjà
        dav.mkcol(base, account)
        dav.mkcol("$base/keypackages", account)
        dav.mkcol("$base/mls", account)
        dav.mkcol("$base/pos", account)
        dav.mkcol("$base/hist", account)

        // 3. config chiffrée + KeyPackage publique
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
        LogFile.log(TAG, "groupe $groupId créé côté WebDAV (config.bin + keypackage)")

        // 4. Partage public éditable → lien d'invitation
        val share = dav.createPublicShare(
            serverUrl = server,
            account = account,
            path = "/$ROOT_FOLDER/$groupId",
            permissions = SHARE_PERMISSIONS,
            password = sharePassword,
        )
        val invite = InviteLink.build(server, share.token, groupId, sharePassword)
        LogFile.log(TAG, "partage public créé (token reçu) -> invite findme://join")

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
     * Rejoint un groupe via un lien findme://join#... (membre, aucun compte requis — le token du
     * lien public sert d'identifiant Basic Auth sur /public.php/webdav/, dont la racine EST le
     * dossier du groupe) :
     * 1. vérifie l'accès au lien public (PROPFIND Depth:0),
     * 2. publie sa KeyPackage MLS dans keypackages/<memberId>.bin (publique par conception),
     * 3. attend le Welcome de l'admin relayé dans mls/ et rejoint le groupe,
     * 4. lit config.bin (chiffré MLS) pour le nom et la rétention du groupe.
     */
    @Throws(Exception::class)
    fun joinGroup(
        invite: InviteLink.Invite,
        memberId: String,
        pollAttempts: Int = 12,
        pollIntervalMs: Long = 5000,
    ): GroupSession {
        val creds = DavCredentials.PublicLink(invite.token, invite.password)
        val root = dav.publicBase(invite.server).trimEnd('/') // racine du partage = dossier du groupe

        // 1. Vérification de l'accès au lien public
        val code = dav.propfind(root, creds, 0)
        if (code == 401 || code == 403) {
            throw MurenaClient.AuthException("Lien public refusé (token invalide, mot de passe erroné ou lien révoqué ?).")
        }
        if (code != 200 && code != 207) {
            throw IOException("Lien public inaccessible (HTTP $code)")
        }

        // 2. KeyPackage publiée — AVANT toute attente : si le moteur MLS n'est pas branché,
        //    on échoue ici, avant d'écrire quoi que ce soit côté serveur.
        val keyPackage = engine.prepareJoin(memberId)
        dav.put("$root/keypackages/$memberId.bin", keyPackage, creds)
        LogFile.log(TAG, "KeyPackage publiée dans keypackages/, attente du Welcome de l'admin…")

        // 3. Attente du Welcome relayé dans mls/ (polling — pas de push en MVP, ADR 14)
        var joined: ByteArray? = null
        outer@ for (i in 0 until pollAttempts) {
            Thread.sleep(pollIntervalMs)
            val messages = dav.list("$root/mls", creds).filter { it.href.endsWith(".bin") }
            for (m in messages) {
                try {
                    val welcome = dav.get(m.href, creds)
                    joined = engine.joinGroup(welcome)
                    LogFile.log(TAG, "Welcome reçu via mls/, groupe rejoint (epoch ${engine.epoch})")
                    break@outer
                } catch (e: Exception) {
                    // Commit/Proposal ou Welcome destiné à un autre membre : on ignore.
                    LogFile.log(TAG, "message mls/ ignoré (${m.href.substringAfterLast('/')}): ${e.message}")
                }
            }
        }
        if (joined == null) {
            throw JoinPendingException(
                "KeyPackage publiée, mais aucun Welcome reçu après ${pollAttempts * pollIntervalMs / 1000} s. " +
                    "Demandez à l'admin d'ouvrir l'app (bouton « Traiter les demandes d'adhésion »)."
            )
        }

        // 4. config.bin déchiffrée (epoch courante) pour nom + rétention
        val configBlob = dav.get("$root/config.bin", creds)
        val config = GroupConfig.fromJson(String(engine.decryptApplicationMessage(configBlob), Charsets.UTF_8))

        return GroupSession(
            server = invite.server,
            groupId = invite.groupId,
            groupName = config.name,
            memberId = memberId,
            role = GroupRole.MEMBER,
            davMode = DavMode.PUBLIC_LINK,
            webdavBase = root, // racine du partage public = dossier du groupe
            publicToken = invite.token,
            publicPassword = invite.password,
            retentionDays = config.retentionDays,
            inviteLink = InviteLink.build(invite.server, invite.token, invite.groupId, invite.password),
        )
    }

    /**
     * Reprend une demande d'adhésion en attente (KeyPackage déjà publiée, JoinPendingException
     * levé) : scrute mls/ à la recherche du Welcome de l'admin. Renvoie la session complète si
     * le Welcome a été trouvé et traité, null sinon (toujours en attente).
     *
     * Le bundle de jointure (clés privées du KeyPackage) doit être présent dans le moteur :
     * l'appelant restaure d'abord celui persisté via SecureStore (MlsKmpEngine.importPendingBundle).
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
                LogFile.log(TAG, "Welcome reçu via mls/, groupe rejoint (epoch ${engine.epoch})")
                // Notre KeyPackage n'a plus lieu d'être : on la supprime (droit 15 du lien public)
                // pour que l'admin ne la re-traite pas comme une nouvelle demande.
                try {
                    dav.delete("$root/keypackages/$memberId.bin", creds)
                } catch (e: Exception) {
                    LogFile.log(TAG, "suppression de notre KeyPackage ignorée: ${e.message}")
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
                // Commit/Proposal ou Welcome destiné à un autre membre : on ignore.
                LogFile.log(TAG, "message mls/ ignoré (${m.href.substringAfterLast('/')}): ${e.message}")
            }
        }
        return null
    }

    /**
     * Admin : traite les demandes d'adhésion — pour chaque KeyPackage publiée dans
     * keypackages/ (sauf la sienne), émet Welcome + Commit MLS relayés dans mls/.
     * Renvoie le nombre d'invitations traitées.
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
                LogFile.log(TAG, "Welcome + Commit émis pour le membre $kpMember")
            } catch (ex: Exception) {
                LogFile.log(TAG, "KeyPackage de $kpMember ignorée: ${ex.message}")
            }
        }
        return count
    }

    /**
     * Exclut un membre (admin, ADR 13) : Commit MLS de retrait → nouvelle époque, l'exclu ne
     * peut plus rien déchiffrer (révocation propre et immédiate, mieux qu'une « nouvelle clé »),
     * relayé dans mls/, puis DELETE de ses fichiers (pos/, keypackages/, hist/<jour>/ — droit 15
     * du lien public éditable).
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
        LogFile.log(TAG, "membre $memberId exclu (commit MLS + DELETE des fichiers)")
    }
}

/** KeyPackage publiée mais Welcome pas encore arrivé (l'admin n'a pas encore ouvert l'app). */
class JoinPendingException(message: String) : Exception(message)
