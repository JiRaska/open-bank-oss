// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.`in`.DecideDelegationLifecycleCommand
import com.openbank.delegation.application.port.`in`.ProposeDelegationLifecycleCommand
import com.openbank.delegation.application.port.`in`.ReviewedLifecycleProposal
import com.openbank.delegation.application.port.out.DelegationLifecycleApprovalRepository
import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.LifecycleApprovalDecision
import com.openbank.delegation.domain.model.ApprovalPolicy
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationLifecycleAction
import com.openbank.delegation.domain.model.DelegationLifecycleApproval
import com.openbank.delegation.domain.model.DelegationLifecycleOperation
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.DelegationStatus
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.governance.ProposalState
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationLifecycleApprovalServiceTest {
    private val approvals: DelegationLifecycleApprovalRepository = mockk()
    private val delegations: DelegationRepository = mockk()
    private val now = Instant.parse("2026-09-02T08:30:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private lateinit var service: DelegationLifecycleApprovalService

    private val grant = DelegationGrant(
        id = UUID.randomUUID(),
        grantorPartyId = UUID.randomUUID(),
        granteePartyId = UUID.randomUUID(),
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = UUID.randomUUID(),
        capabilities = setOf(DelegationCapability.ACCOUNT_READ_BALANCES),
        approvalPolicy = ApprovalPolicy.SOLO,
        validFrom = OffsetDateTime.ofInstant(now.minusSeconds(3600), ZoneOffset.UTC),
        validTo = null,
        status = DelegationStatus.ACTIVE,
        createdAt = OffsetDateTime.ofInstant(now.minusSeconds(3600), ZoneOffset.UTC),
        updatedAt = OffsetDateTime.ofInstant(now.minusSeconds(3600), ZoneOffset.UTC),
    )

    @BeforeEach
    fun setUp() {
        service = DelegationLifecycleApprovalService(approvals, delegations, clock)
        coEvery { delegations.findById(grant.id) } returns grant
        coEvery { approvals.findByRequestKey(any()) } returns null
    }

    @Test
    fun `both votes bind the exact maker and grant revision before a decision is planned`(): Unit = runBlocking {
        val proposal = proposed("maker").copy(expectedLifecycleRevision = grant.lifecycleRevision)
        coEvery { approvals.decideAtomically(proposal.id, any()) } coAnswers {
            arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(proposal, grant).approval
        }
        val checked = ReviewedLifecycleProposal("maker", grant.lifecycleRevision)
        listOf(false, true).forEach { approve ->
            val vote = DecideDelegationLifecycleCommand(proposal.id, approve, "checker", "checked", "person-b", checked)
            listOf(
                checked.copy(proposedBy = "other"),
                checked.copy(expectedLifecycleRevision = grant.lifecycleRevision + 1),
            ).forEach { changed ->
                assertThatThrownBy { runBlocking { service.decide(vote.copy(reviewed = changed)) } }
                    .isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
            }
            assertThatThrownBy { runBlocking { service.decide(vote.copy(decidedBy = "maker")) } }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
            assertThatThrownBy { runBlocking { service.decide(vote.copy(checkerPerson = "person-a")) } }
                .isInstanceOf(SelfApprovalNotAllowedException::class.java)
            assertThatThrownBy { runBlocking { service.decide(vote.copy(reviewed = null)) } }
                .isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
            assertThat(service.decide(vote).checkerPerson).isEqualTo("person-b")
        }
    }

    @Test
    fun `maker cannot reject their own proposal`(): Unit = runBlocking {
        val approval = proposed("maker")
        coEvery { approvals.decideAtomically(approval.id, any()) } coAnswers {
            arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(approval, grant).approval
        }

        assertThatThrownBy {
            runBlocking {
                service.decide(DecideDelegationLifecycleCommand(approval.id, false, "maker", "checked", "person-b"))
            }
        }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
    }

    @Test
    fun `approval executes a revision matched lifecycle transition with stamped event`(): Unit = runBlocking {
        val approval = proposed("maker").copy(expectedLifecycleRevision = grant.lifecycleRevision)
        var plan: LifecycleApprovalDecision? = null
        coEvery { approvals.decideAtomically(approval.id, any()) } coAnswers {
            plan = arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(approval, grant)
            plan!!.approval
        }

        val result = service.decide(
            decision(approval, true, "evidence verified"),
        )

        assertThat(plan).isInstanceOf(LifecycleApprovalDecision.Executed::class.java)
        assertThat(result.state).isEqualTo(ProposalState.EXECUTED)
        assertThat(result.executedAt).isEqualTo(now)
    }

    @Test
    fun `rejection records both immutable reasons`(): Unit = runBlocking {
        val approval = proposed("maker")
        var plan: LifecycleApprovalDecision? = null
        coEvery { approvals.decideAtomically(approval.id, any()) } coAnswers {
            plan = arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(approval, grant)
            plan!!.approval
        }

        val result = service.decide(
            decision(approval, false, "evidence insufficient"),
        )

        assertThat(plan).isInstanceOf(LifecycleApprovalDecision.Rejected::class.java)
        assertThat(result.state).isEqualTo(ProposalState.REJECTED)
        assertThat(result.action.reason).isEqualTo("fraud signal 42")
        assertThat(result.decisionReason).isEqualTo("evidence insufficient")
    }

    @Test
    fun `an identical terminal rejection is a side effect free replay`(): Unit = runBlocking {
        val terminal = proposed("maker").copy(
            state = ProposalState.REJECTED,
            decidedBy = "checker",
            checkerPerson = "person-b",
            decidedAt = now,
            decisionReason = "evidence verified",
        )
        var plan: LifecycleApprovalDecision? = null
        coEvery { approvals.decideAtomically(terminal.id, any()) } coAnswers {
            plan = arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(terminal, grant)
            plan!!.approval
        }

        val replay = decision(terminal, false, "evidence verified")
        assertThatThrownBy { runBlocking { service.decide(replay.copy(checkerPerson = "person-c")) } }
            .isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
        service.decide(replay)

        assertThat(plan).isInstanceOf(LifecycleApprovalDecision.Replayed::class.java)
    }

    @Test
    fun `reusing a request id for different content is refused`(): Unit = runBlocking {
        val existing = proposed("maker")
        coEvery { approvals.findByRequestKey(existing.requestKey) } returns existing

        assertThatThrownBy {
            runBlocking {
                service.propose(
                    ProposeDelegationLifecycleCommand(
                        grant.id,
                        DelegationLifecycleOperation.REVOKE,
                        "different action",
                        "maker",
                        existing.requestKey,
                        "person-a",
                    ),
                )
            }
        }.isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
    }

    @Test
    fun `identical request id replay returns evidence even after target state changes`(): Unit = runBlocking {
        val existing = proposed("maker")
        coEvery { approvals.findByRequestKey(existing.requestKey) } returns existing
        coEvery { delegations.findById(grant.id) } returns grant.copy(status = DelegationStatus.SUSPENDED)

        val replay = service.propose(
            ProposeDelegationLifecycleCommand(
                grant.id,
                DelegationLifecycleOperation.SUSPEND,
                existing.action.reason,
                "maker",
                existing.requestKey,
                "person-a",
            ),
        )

        assertThat(replay).isEqualTo(existing)
    }

    @Test
    fun `reinstate cannot be proposed for an active grant`(): Unit = runBlocking {
        assertThatThrownBy {
            runBlocking {
                service.propose(
                    ProposeDelegationLifecycleCommand(
                        grant.id,
                        DelegationLifecycleOperation.REINSTATE,
                        "restore after review",
                        "maker",
                        "request-2",
                        "person-a",
                    ),
                )
            }
        }.isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
    }

    @Test
    fun `approval whose observed revision changed is refused without an execution plan`(): Unit = runBlocking {
        val approval = proposed("maker").copy(expectedLifecycleRevision = grant.lifecycleRevision)
        coEvery { approvals.decideAtomically(approval.id, any()) } coAnswers {
            arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(approval, grant.copy(lifecycleRevision = grant.lifecycleRevision + 1)).approval
        }

        assertThatThrownBy {
            runBlocking {
                service.decide(decision(approval, true, "evidence verified"))
            }
        }.isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
            .hasMessageContaining("stale")
    }

    @Test
    fun `legacy proposal without an observed revision remains non executable`(): Unit = runBlocking {
        val legacy = proposed("maker").copy(makerPerson = null)
        coEvery { approvals.decideAtomically(legacy.id, any()) } coAnswers {
            arg<(DelegationLifecycleApproval, DelegationGrant?) -> LifecycleApprovalDecision>(1)
                .invoke(legacy, grant).approval
        }

        assertThatThrownBy {
            runBlocking {
                service.decide(decision(legacy, true, "evidence verified"))
            }
        }.isInstanceOf(DelegationLifecycleApprovalConflict::class.java)
            .hasMessageContaining("legacy")
    }

    private fun decision(approval: DelegationLifecycleApproval, approve: Boolean, reason: String) =
        DecideDelegationLifecycleCommand(
            approval.id,
            approve,
            "checker",
            reason,
            "person-b",
            ReviewedLifecycleProposal("maker", grant.lifecycleRevision),
        )

    private fun proposed(maker: String) = DelegationLifecycleApproval(
        id = UUID.randomUUID(),
        action = DelegationLifecycleAction(grant.id, DelegationLifecycleOperation.SUSPEND, "fraud signal 42"),
        requestKey = "request-1",
        proposedBy = maker,
        makerPerson = "person-a",
        expectedLifecycleRevision = grant.lifecycleRevision,
        proposedAt = now.minusSeconds(60),
    )
}
