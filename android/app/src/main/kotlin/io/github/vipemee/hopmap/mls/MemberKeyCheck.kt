package io.github.vipemee.hopmap.mls

import android.content.Context
import io.github.vipemee.hopmap.auth.SecureStore

/**
 * A1-8: compares the group's current member keys with the remembered ones (trust on first use).
 * New members are remembered; a member whose key changed loses its "verified" mark and stays
 * flagged until the user accepts the new key ([acceptAll]) after checking it in person.
 */
object MemberKeyCheck {

    /** Members of [groupId] whose key changed since first seen. Empty if [engine] holds another group. */
    fun check(context: Context, engine: MlsEngine, groupId: String): Set<String> {
        if (!engine.groupId.equals(groupId, ignoreCase = true)) return emptySet()
        val stored = SecureStore.loadMemberKeys(context, groupId)
        val (changed, updated) = SafetyNumbers.detectChanges(engine.memberSignatureKeys(), stored.keys)
        val verified = stored.verified - changed
        if (updated != stored.keys || verified != stored.verified) {
            SecureStore.saveMemberKeys(context, groupId, SecureStore.MemberKeys(updated, verified))
        }
        return changed
    }

    /** The user compared the safety numbers: remember the current keys and mark everyone verified. */
    fun acceptAll(context: Context, engine: MlsEngine, groupId: String) {
        val current = engine.memberSignatureKeys()
        SecureStore.saveMemberKeys(
            context, groupId,
            SecureStore.MemberKeys(current.mapValues { SafetyNumbers.keyFingerprint(it.value) }, current.keys),
        )
    }
}
