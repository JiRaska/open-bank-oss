// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.McpClientActionCreateOutcome
import com.openbank.delegation.application.port.out.McpClientActionDecision
import com.openbank.delegation.application.port.out.McpClientAggregate
import com.openbank.delegation.application.port.out.McpOperatorAudit
import com.openbank.delegation.application.port.out.McpOperatorConnectionView
import com.openbank.delegation.application.port.out.McpOperatorReadModel
import com.openbank.delegation.application.port.out.McpOperatorStore
import com.openbank.delegation.application.port.out.SuspendOutcome
import com.openbank.delegation.domain.event.McpRevocationReason
import com.openbank.delegation.domain.model.BreakGlassReview
import com.openbank.delegation.domain.model.BreakGlassReviewState
import com.openbank.delegation.domain.model.McpClientActionApproval
import com.openbank.delegation.domain.model.McpClientActionOperation
import com.openbank.delegation.domain.model.McpClientSuspension
import com.openbank.delegation.domain.model.McpClientSuspensionState
import com.openbank.delegation.domain.model.McpOperatorConflict
import com.openbank.delegation.domain.model.McpOperatorReasonCode
import com.openbank.delegation.domain.model.McpOperatorSelfReviewException
import com.openbank.libs.approval.SelfApprovalNotAllowedException
import com.openbank.libs.governance.ProposalState
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** ADR-0384 D4: direction-governed operator controls — who may do what, alone or with a second person. */
class McpOperatorServiceTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-02T10:00:00Z"), ZoneOffset.UTC)
    private val store = FakeStore(clock)
    private val service = McpOperatorService(store, store, clock)
    private val client = "mcp-client-a"

    @Test
    fun `suspend is single actor and opens a 24h review owed by someone else`(): Unit = runBlocking {
        val outcome = service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)

        assertThat(outcome.changed).isTrue()
        assertThat(store.isSuspended(client)).isTrue()
        assertThat(outcome.review!!.dueAt).isEqualTo(Instant.parse("2026-12-03T10:00:00Z"))
        assertThatThrownBy {
            runBlocking { service.closeReview(outcome.review!!.id, "alice", BreakGlassReviewState.CONFIRMED) }
        }
            .isInstanceOf(McpOperatorSelfReviewException::class.java)
        assertThat(service.closeReview(outcome.review!!.id, "bob", BreakGlassReviewState.CONFIRMED).state)
            .isEqualTo(BreakGlassReviewState.CONFIRMED)
    }

    @Test
    fun `unsuspend never takes effect on the maker alone`(): Unit = runBlocking {
        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        val proposal = service.propose(
            client,
            McpClientActionOperation.UNSUSPEND,
            McpOperatorReasonCode.INCIDENT_RESOLVED,
            "alice",
            "k1",
        )

        assertThat(store.isSuspended(client)).isTrue()
        assertThatThrownBy { runBlocking { service.decide(proposal.id, "alice", true, "lift") } }
            .isInstanceOf(SelfApprovalNotAllowedException::class.java)
        assertThat(store.isSuspended(client)).isTrue()

        val executed = service.decide(proposal.id, "bob", true, "verified fix")

        assertThat(executed.state).isEqualTo(ProposalState.EXECUTED)
        assertThat(store.isSuspended(client)).isFalse()
    }

    @Test
    fun `an unsuspend proposed before a re-suspension cannot lift the newer one`(): Unit = runBlocking {
        service.suspendClient(client, "alice", McpOperatorReasonCode.SUSPECTED_ABUSE)
        val stale = service.propose(
            client,
            McpClientActionOperation.UNSUSPEND,
            McpOperatorReasonCode.INCIDENT_RESOLVED,
            "alice",
            "k1",
        )
        store.forceRevision(client)

        assertThatThrownBy { runBlocking { service.decide(stale.id, "bob", true, "ok") } }
            .isInstanceOf(McpOperatorConflict::class.java)
        assertThat(store.isSuspended(client)).isTrue()
    }

    @Test
    fun `bulk revoke executes only on a second operator's approval, and a rejection does nothing`(): Unit =
        runBlocking {
            val p1 = service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k1",
            )
            service.decide(p1.id, "bob", false, "not warranted")
            assertThat(store.bulkRevoked).isEmpty()

            val p2 = service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k2",
            )
            service.decide(p2.id, "bob", true, "confirmed compromise")
            assertThat(store.bulkRevoked).containsExactly(client)
        }

    @Test
    fun `unsuspend of a client that is not suspended is refused`(): Unit = runBlocking {
        assertThatThrownBy {
            runBlocking {
                service.propose(
                    client,
                    McpClientActionOperation.UNSUSPEND,
                    McpOperatorReasonCode.FALSE_POSITIVE,
                    "alice",
                    "k1",
                )
            }
        }.isInstanceOf(McpOperatorConflict::class.java)
    }

    @Test
    fun `a request key is bound to one proposal`(): Unit = runBlocking {
        val first = service.propose(
            client,
            McpClientActionOperation.BULK_REVOKE,
            McpOperatorReasonCode.CLIENT_COMPROMISED,
            "alice",
            "k1",
        )
        assertThat(
            service.propose(
                client,
                McpClientActionOperation.BULK_REVOKE,
                McpOperatorReasonCode.CLIENT_COMPROMISED,
                "alice",
                "k1",
            ).id,
        )
            .isEqualTo(first.id)
        assertThatThrownBy {
            runBlocking {
                service.propose(
                    "other-client",
                    McpClientActionOperation.BULK_REVOKE,
                    McpOperatorReasonCode.CLIENT_COMPROMISED,
                    "alice",
                    "k1",
                )
            }
        }.isInstanceOf(McpOperatorConflict::class.java)
    }

    /** In-memory store that applies the decision plan the way the Postgres store does. */
    private class FakeStore(private val clock: Clock) :
        McpOperatorStore,
        McpOperatorReadModel {
        val suspensions = mutableMapOf<String, McpClientSuspension>()
        val reviews = mutableMapOf<UUID, BreakGlassReview>()
        val approvals = mutableMapOf<UUID, McpClientActionApproval>()
        val bulkRevoked = mutableListOf<String>()

        fun forceRevision(clientId: String) {
            suspensions[clientId] = suspensions.getValue(clientId).let { it.copy(revision = it.revision + 1) }
        }

        override suspend fun isSuspended(clientId: String) = suspensions[clientId]?.suspended == true
        override suspend fun findSuspension(clientId: String) = suspensions[clientId]

        override suspend fun suspend(
            clientId: String,
            actor: String,
            reason: McpOperatorReasonCode,
            at: Instant,
        ): SuspendOutcome {
            val current = suspensions[clientId]
            if (current?.suspended == true) return SuspendOutcome(current, null, false)
            val next =
                McpClientSuspension(
                    clientId,
                    McpClientSuspensionState.SUSPENDED,
                    (current?.revision ?: 0) + 1,
                    actor,
                    reason,
                    at,
                )
            suspensions[clientId] = next
            val review =
                BreakGlassReview(
                    UUID.randomUUID(),
                    clientId,
                    next.revision,
                    actor,
                    at,
                    at.plus(BreakGlassReview.DUE_AFTER),
                )
            reviews[review.id] = review
            return SuspendOutcome(next, review, true)
        }

        override suspend fun revokeConnection(
            connectionId: UUID,
            reason: McpRevocationReason,
            audit: McpOperatorAudit,
        ): Int? = 0

        override suspend fun createApproval(candidate: McpClientActionApproval): McpClientActionCreateOutcome {
            approvals.values.firstOrNull {
                it.proposedBy == candidate.proposedBy &&
                    it.requestKey == candidate.requestKey
            }
                ?.let { return McpClientActionCreateOutcome.Replayed(it) }
            approvals[candidate.id] = candidate
            return McpClientActionCreateOutcome.Created(candidate)
        }

        override suspend fun findApproval(id: UUID) = approvals[id]
        override suspend fun findApprovalByRequestKey(actor: String, requestKey: String) =
            approvals.values.firstOrNull {
                it.requestKey ==
                    requestKey
            }
        override suspend fun listApprovals(state: ProposalState?, limit: Int) = approvals.values.toList()

        override suspend fun decideAtomically(
            id: UUID,
            decide: (McpClientActionApproval, McpClientSuspension?) -> McpClientActionDecision,
        ): McpClientActionApproval? {
            val approval = approvals[id] ?: return null
            val decision = decide(approval, suspensions[approval.action.clientId])
            when (decision) {
                is McpClientActionDecision.ExecuteUnsuspend -> {
                    val s = suspensions.getValue(approval.action.clientId)
                    suspensions[s.clientId] =
                        s.copy(
                            state = McpClientSuspensionState.ACTIVE,
                            revision = s.revision + 1,
                            changedAt = clock.instant(),
                        )
                }

                is McpClientActionDecision.ExecuteBulkRevoke -> bulkRevoked += approval.action.clientId

                else -> Unit
            }
            approvals[id] = decision.approval
            return decision.approval
        }

        override suspend fun listReviews(state: BreakGlassReviewState?, limit: Int) = reviews.values.toList()

        override suspend fun closeReview(id: UUID, close: (BreakGlassReview) -> BreakGlassReview): BreakGlassReview? =
            reviews[id]?.let(close)?.also { reviews[id] = it }

        override suspend fun clientAggregates(): List<McpClientAggregate> = emptyList()
        override suspend fun connectionsForParty(partyId: UUID): List<McpOperatorConnectionView> = emptyList()
    }
}
