package org.findme.app.mls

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
 * Contenu de config.bin (chiffré MLS avant écriture WebDAV) : configuration du groupe.
 * Rétention par groupe, défaut 30 jours (ADR 9, purge coopérative côté clients en MVP).
 */
data class GroupConfig(
    val version: Int = 1,
    val groupId: String,
    val name: String,
    val retentionDays: Int, // 0 = illimité
    val createdBy: String,  // memberId de l'admin (créateur)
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

/** Comment l'app atteint le dossier WebDAV du groupe. */
enum class DavMode { ACCOUNT, PUBLIC_LINK }

/** Session de groupe active, persistée chiffrée via SecureStore. */
data class GroupSession(
    val server: String,
    val groupId: String,
    val groupName: String,
    val memberId: String,
    val role: GroupRole,
    val davMode: DavMode,
    val webdavBase: String,     // base WebDAV résolue (compte ou lien public), ex. .../FindMe/<groupId>/
    val publicToken: String?,   // renseigné par le créateur (admin) et les membres (lien public)
    val publicPassword: String?,
    val retentionDays: Int,
    val inviteLink: String,
)

/**
 * Lien d'invitation findme://join#server=...&token=...&group=...(&pw=...) — affiché en QR/texte
 * par le créateur. **La clé de groupe n'y figure JAMAIS** : l'adhésion MLS se fait par
 * KeyPackage/Welcome relayés chiffrés dans le dossier (docs/BACKEND-WEBDAV.md §3).
 */
object InviteLink {

    const val SCHEME = "findme"
    const val HOST = "join"

    fun build(server: String, token: String, groupId: String, password: String? = null): String {
        fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8.name())
        val frag = buildString {
            append("server=").append(enc(server))
            append("&token=").append(enc(token))
            append("&group=").append(enc(groupId))
            if (!password.isNullOrEmpty()) append("&pw=").append(enc(password))
        }
        return "$SCHEME://$HOST#$frag"
    }

    data class Invite(
        val server: String,
        val token: String,
        val groupId: String,
        val password: String?,
    )

    /** Parse un lien findme://join#... Renvoie null si le lien est invalide. */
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
            val server = params["server"] ?: return null
            val token = params["token"] ?: return null
            val group = params["group"] ?: return null
            Invite(server = server, token = token, groupId = group, password = params["pw"])
        } catch (e: Exception) {
            null
        }
    }
}
