package io.github.vipemee.hopmap.mls

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

data class MemberInfo(
    val memberId: String,
    val displayName: String?,
    val role: String,
    val addedAt: String,
)

/**
 * Content of config.bin (MLS-encrypted before WebDAV write): group configuration.
 * Per-group retention, default 30 days (ADR 9, cooperative client-side purge in MVP).
 */
data class GroupConfig(
    val version: Int = 1,
    val groupId: String,
    val name: String,
    val retentionDays: Int, // 0 = unlimited
    val createdBy: String,  // memberId of the admin (creator)
    val createdAt: String,  // ISO-8601 UTC
    val members: List<MemberInfo> = emptyList(),
) {
    fun toJson(): String {
        val o = JSONObject()
        o.put("version", version)
        o.put("groupId", groupId)
        o.put("name", name)
        o.put("retentionDays", retentionDays)
        o.put("createdBy", createdBy)
        o.put("createdAt", createdAt)
        val arr = JSONArray()
        for (m in members) {
            val mo = JSONObject()
            mo.put("memberId", m.memberId)
            if (m.displayName != null) mo.put("displayName", m.displayName)
            mo.put("role", m.role)
            mo.put("addedAt", m.addedAt)
            arr.put(mo)
        }
        o.put("members", arr)
        return o.toString()
    }

    companion object {
        fun fromJson(s: String): GroupConfig {
            val o = JSONObject(s)
            val members = mutableListOf<MemberInfo>()
            val arr = o.optJSONArray("members")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val mo = arr.getJSONObject(i)
                    val dn = mo.optString("displayName")
                    members.add(
                        MemberInfo(
                            memberId = mo.getString("memberId"),
                            displayName = if (dn.isNullOrEmpty()) null else dn,
                            role = mo.optString("role", GroupRole.MEMBER.name),
                            addedAt = mo.optString("addedAt", ""),
                        )
                    )
                }
            }
            return GroupConfig(
                version = o.optInt("version", 1),
                groupId = o.getString("groupId"),
                name = o.getString("name"),
                retentionDays = o.optInt("retentionDays", 30),
                createdBy = o.getString("createdBy"),
                createdAt = o.optString("createdAt", ""),
                members = members,
            )
        }
    }
}

enum class GroupRole { ADMIN, MEMBER }

/** How the app reaches the group's WebDAV folder. */
enum class DavMode { ACCOUNT, PUBLIC_LINK }

/** Active group session, persisted encrypted via SecureStore. */
data class GroupSession(
    val server: String,
    val groupId: String,
    val groupName: String,
    val memberId: String,
    val role: GroupRole,
    val davMode: DavMode,
    val webdavBase: String,     // resolved WebDAV base (account or public link), e.g. .../HopMap/<groupId>/
    val publicToken: String?,   // set by the creator (admin) and the members (public link)
    val publicPassword: String?,
    val retentionDays: Int,
    val inviteLink: String,
) {
    fun toJson(): String = org.json.JSONObject().apply {
        put("server", server); put("groupId", groupId); put("groupName", groupName)
        put("memberId", memberId); put("role", role.name); put("davMode", davMode.name)
        put("webdavBase", webdavBase); put("publicToken", publicToken); put("publicPassword", publicPassword)
        put("retentionDays", retentionDays); put("inviteLink", inviteLink)
    }.toString()

    companion object {
        fun fromJson(s: String): GroupSession {
            val o = org.json.JSONObject(s)
            return GroupSession(
                server = o.getString("server"),
                groupId = o.getString("groupId"),
                groupName = o.optString("groupName"),
                memberId = o.getString("memberId"),
                role = GroupRole.valueOf(o.getString("role")),
                davMode = DavMode.valueOf(o.getString("davMode")),
                webdavBase = o.getString("webdavBase"),
                publicToken = o.optString("publicToken").ifEmpty { null },
                publicPassword = o.optString("publicPassword").ifEmpty { null },
                retentionDays = o.optInt("retentionDays", 30),
                inviteLink = o.optString("inviteLink"),
            )
        }
    }
}

/**
 * Invite link hopmap://join#group=... (server=... only when it differs from the member's own
 * Murena server — normally omitted: the link is then short enough to copy-paste or type,
 * e.g. hopmap://join#group=47fc868b0bc1…). The link carries NO credential: the member joins
 * with their own Murena account, and the group folder is shared to that account (OCS
 * shareType=0) when the admin adds the member. **The group key is NEVER in the link**: MLS
 * membership happens via KeyPackage/Welcome relayed encrypted in the folder.
 *
 * Per-invitee fields (sent only in that invitee's e-mail):
 * - `k`: join secret authenticating the invitee's KeyPackage (A1-4, see [JoinAuth]);
 * - `by`: the inviting account, `n`: the group name, shown before the invitee accepts (A1-7).
 *   Display only: the group folder share itself (made by the inviter's account) is what the
 *   server enforces.
 */
object InviteLink {

    const val SCHEME = "hopmap"
    const val HOST = "join"

    fun build(
        groupId: String,
        server: String? = null,
        joinSecret: String? = null,
        inviter: String? = null,
        groupName: String? = null,
    ): String {
        fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8.name())
        val frag = buildString {
            append("group=").append(enc(groupId))
            if (!server.isNullOrEmpty()) append("&server=").append(enc(server))
            if (!joinSecret.isNullOrEmpty()) append("&k=").append(enc(joinSecret))
            if (!inviter.isNullOrEmpty()) append("&by=").append(enc(inviter))
            if (!groupName.isNullOrEmpty()) append("&n=").append(enc(groupName))
        }
        return "$SCHEME://$HOST#$frag"
    }

    data class Invite(
        val groupId: String,
        val server: String? = null,     // null = the member's own signed-in Murena server
        val joinSecret: String? = null, // per-invitee secret (A1-4); null = old link, join refused
        val inviter: String? = null,    // inviting account, display only
        val groupName: String? = null,  // display only
    )

    /** Parses a hopmap://join#... link. Returns null if the link is invalid. */
    fun parse(link: String): Invite? {
        return try {
            if (!link.startsWith("$SCHEME://$HOST#")) return null
            val hash = link.substringAfter('#')
            if (hash.isEmpty()) return null
            val params = hash.split('&').mapNotNull { part ->
                val kv = part.split('=', limit = 2)
                if (kv.size == 2) {
                    kv[0] to URLDecoder.decode(kv[1], StandardCharsets.UTF_8.name())
                } else {
                    null
                }
            }.toMap()
            val group = params["group"] ?: return null
            // groupId is a 32-hex id: refuse anything else (it ends up in WebDAV paths).
            if (!Regex("^[0-9a-f]{32}$").matches(group)) return null
            Invite(
                groupId = group,
                server = params["server"],
                joinSecret = params["k"]?.takeIf { Regex("^[A-Za-z0-9_-]{22}$").matches(it) },
                inviter = params["by"]?.take(100),
                groupName = params["n"]?.take(100),
            )
        } catch (e: Exception) {
            null
        }
    }
}
