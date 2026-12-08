package io.github.vipemee.hopmap.mls

import com.vitorpamplona.mls.group.GroupView
import com.vitorpamplona.mls.group.MlsGroupPolicy
import com.vitorpamplona.mls.group.PendingProposal
import com.vitorpamplona.mls.messages.Proposal

/**
 * Strict MLS policy (work plan A1-8), replacing `MlsGroupPolicy.Permissive`.
 *
 * Permissive keeps the library defaults, which let ANY member propose or commit Add/Remove/ReInit.
 * In HopMap only the group creator manages membership, and the creator is always leaf 0 (the
 * group is created with them as its single member, and they are never removed: deleting the
 * group is how it ends). So membership changes — Add, Remove, ReInit, GroupContextExtensions —
 * are accepted only when proposed and committed by leaf 0. Every member enforces it when
 * processing the commit, so a malicious member cannot add a device of their own, evict someone,
 * or swap the group's parameters. Updates of one's own leaf (key rotation) stay allowed.
 */
object AdminOnlyMembershipPolicy : MlsGroupPolicy {

    const val ADMIN_LEAF = 0

    private fun isMembershipChange(p: Proposal): Boolean =
        p is Proposal.Add || p is Proposal.Remove || p is Proposal.ReInit || p is Proposal.GroupContextExtensions

    override fun authorizeProposal(group: GroupView, proposal: PendingProposal) {
        if (isMembershipChange(proposal.proposal) && proposal.senderLeafIndex != ADMIN_LEAF) {
            throw SecurityException("membership change proposed by a non-admin member (leaf ${proposal.senderLeafIndex}) refused")
        }
        super.authorizeProposal(group, proposal)
    }

    override fun authorizeCommit(group: GroupView, proposals: List<PendingProposal>, committerLeafIndex: Int) {
        if (committerLeafIndex != ADMIN_LEAF && proposals.any { isMembershipChange(it.proposal) }) {
            throw SecurityException("membership change committed by a non-admin member (leaf $committerLeafIndex) refused")
        }
        super.authorizeCommit(group, proposals, committerLeafIndex)
    }
}
