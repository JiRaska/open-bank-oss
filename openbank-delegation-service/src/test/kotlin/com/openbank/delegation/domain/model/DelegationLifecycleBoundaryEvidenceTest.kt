// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.governance.ProposalState
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class DelegationLifecycleBoundaryEvidenceTest {
    private val id = UUID.fromString("00000000-0000-0000-0000-000000000711")
    private val delegationId = UUID.fromString("00000000-0000-0000-0000-000000000712")
    private val proposedAt = Instant.parse("2026-11-29T12:00:00Z")
    private val decidedAt = proposedAt.plusSeconds(60)
    private val executedAt = proposedAt.plusSeconds(120)
    private val action = DelegationLifecycleAction(delegationId, DelegationLifecycleOperation.SUSPEND, "risk review")

    private fun approval(
        state: ProposalState = ProposalState.PROPOSED,
        requestKey: String = "request-42",
        proposedBy: String = "maker-7",
        expectedLifecycleRevision: Long? = 0,
        decisionReason: String? = null,
    ) = DelegationLifecycleApproval(
        id = id,
        action = action,
        requestKey = requestKey,
        proposedBy = proposedBy,
        proposedAt = proposedAt,
        expectedLifecycleRevision = expectedLifecycleRevision,
        state = state,
        decidedBy = if (state == ProposalState.PROPOSED) null else "checker-9",
        decidedAt = if (state == ProposalState.PROPOSED) null else decidedAt,
        decisionReason = decisionReason,
        executedAt = if (state == ProposalState.EXECUTED) executedAt else null,
    )

    @Test
    fun `request identity and proposer accept the exact persistence ceiling`() {
        val atLimit = approval(requestKey = "r".repeat(200), proposedBy = "p".repeat(200))

        assertThat(atLimit.requestKey).isEqualTo("r".repeat(200))
        assertThat(atLimit.proposedBy).isEqualTo("p".repeat(200))
        assertThat(atLimit.expectedLifecycleRevision).isZero()
        assertThatThrownBy { approval(requestKey = "r".repeat(201)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { approval(proposedBy = "p".repeat(201)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { approval(expectedLifecycleRevision = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `decision reason limit is inclusive and blank rejection evidence is refused`() {
        val reason = "d".repeat(DelegationLifecycleAction.MAX_REASON_LENGTH)
        val rejected = approval(state = ProposalState.REJECTED, decisionReason = reason)

        assertThat(rejected.decisionReason).isEqualTo(reason)
        assertThat(rejected.decidedBy).isEqualTo("checker-9")
        assertThat(rejected.decidedAt).isEqualTo(decidedAt)
        assertThat(rejected.executedAt).isNull()
        assertThatThrownBy {
            approval(state = ProposalState.REJECTED, decisionReason = "d".repeat(501))
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { approval(state = ProposalState.REJECTED, decisionReason = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `proposal conversion preserves every maker checker evidence field`() {
        val executed = approval(state = ProposalState.EXECUTED, decisionReason = "verified independently")

        val proposal = executed.toProposal()

        assertThat(proposal.id).isEqualTo(id.toString())
        assertThat(proposal.action).isEqualTo(action)
        assertThat(proposal.proposedBy).isEqualTo("maker-7")
        assertThat(proposal.proposedAt).isEqualTo(proposedAt)
        assertThat(proposal.state).isEqualTo(ProposalState.EXECUTED)
        assertThat(proposal.decidedBy).isEqualTo("checker-9")
        assertThat(proposal.decidedAt).isEqualTo(decidedAt)
        assertThat(proposal.decisionReason).isEqualTo("verified independently")
        assertThat(proposal.executedAt).isEqualTo(executedAt)
        assertThat(executed.withProposal(proposal)).isEqualTo(executed)
    }

    @Test
    fun `lifecycle action reason accepts five hundred characters and refuses blank or longer input`() {
        val atLimit = DelegationLifecycleAction(
            delegationId,
            DelegationLifecycleOperation.REVOKE,
            "x".repeat(500),
        )

        assertThat(atLimit.reason).hasSize(500)
        assertThat(atLimit.operation).isEqualTo(DelegationLifecycleOperation.REVOKE)
        assertThatThrownBy { action.copy(reason = " ") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { action.copy(reason = "x".repeat(501)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
