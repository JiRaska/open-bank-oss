// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.application.usecase

import com.openbank.fraud.application.port.out.CounterpartyKeyPort
import com.openbank.fraud.application.port.out.McpShadowSummary
import com.openbank.fraud.application.port.out.McpShadowVerdictRepository
import com.openbank.fraud.application.port.out.PartyProposalCounts
import com.openbank.fraud.application.port.out.PayeeHistoryRepository
import com.openbank.fraud.application.port.out.RecordedMcpShadowVerdict
import com.openbank.fraud.domain.mcp.McpRiskReason
import com.openbank.fraud.domain.mcp.McpShadowAssessment
import com.openbank.fraud.domain.model.PayeeHistory
import com.openbank.libs.fincrime.CounterpartyAccount
import com.openbank.libs.fincrime.CounterpartyRef
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class McpProposalShadowServiceTest {

    private val now = Instant.parse("2026-12-02T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val account = UUID.randomUUID()
    private val party = UUID.randomUUID()
    private val payee = CounterpartyRef.fromIban("CZ65 0800 0000 1920 0014 5399").account

    private class FakeRepo : McpShadowVerdictRepository {
        val rows = mutableMapOf<UUID, RecordedMcpShadowVerdict>()
        override suspend fun find(proposalId: UUID) = rows[proposalId]
        override suspend fun insertIfAbsent(record: RecordedMcpShadowVerdict) =
            rows.getOrPut(record.proposalId) { record }
        override suspend fun countForParty(
            partyId: UUID,
            since: Instant,
            excludeProposalId: UUID,
        ): PartyProposalCounts {
            val r = rows.values.filter {
                it.partyId == partyId &&
                    it.assessedAt >= since &&
                    it.proposalId != excludeProposalId
            }
            return PartyProposalCounts(r.size.toLong(), r.count { it.newPayee == true }.toLong())
        }
        override suspend fun summarySince(since: Instant) =
            McpShadowSummary(since, 0, emptyMap(), emptyMap(), emptyMap())
    }

    private class FakePayees(val known: Set<String>) : PayeeHistoryRepository {
        override suspend fun recordPayment(
            accountId: UUID,
            payeeIdentifier: String,
            transactionId: UUID?,
            occurredAt: Instant,
        ) = Unit
        override suspend fun findHistory(accountId: UUID, payeeIdentifier: String) = if (payeeIdentifier in
            known
        ) {
            PayeeHistory(accountId, payeeIdentifier, Instant.EPOCH, Instant.EPOCH, 1)
        } else {
            null
        }
    }

    private val recorded = mutableListOf<McpShadowAssessment>()

    private fun service(repo: FakeRepo, known: Set<String> = emptySet(), keyed: Boolean = true) =
        McpProposalShadowService(
            repo,
            FakePayees(known),
            object : CounterpartyKeyPort {
                override fun key(account: CounterpartyAccount) = if (keyed) "cp2:k1:${account.value}" else null
            },
            { recorded += it },
            clock,
        )

    private fun command(id: UUID = UUID.randomUUID()) = McpProposalAssessmentCommand(
        proposalId = id,
        partyId = party,
        debtorAccountId = account,
        mcpClientId = "client-a",
        amount = BigDecimal("120.00"),
        currency = "EUR",
        counterparty = payee,
        connectedAt = now.minusSeconds(7_200),
        proposedAt = now.minusSeconds(300),
        keyNovel = false,
        synthetic = false,
    )

    @Test
    fun `a never-paid payee is derived as NEW_PAYEE from keyed history`() = runBlocking<Unit> {
        val r = service(FakeRepo()).assess(command())
        assertThat(r.newPayee).isTrue()
        assertThat(r.assessment.reasons).contains(McpRiskReason.NEW_PAYEE)
    }

    @Test
    fun `a paid payee is not new`() = runBlocking<Unit> {
        val r = service(FakeRepo(), known = setOf("cp2:k1:${payee.value}")).assess(command())
        assertThat(r.newPayee).isFalse()
        assertThat(r.assessment.reasons).doesNotContain(McpRiskReason.NEW_PAYEE)
    }

    @Test
    fun `no HMAC key means PAYEE_UNKNOWN, never a guess of known`() = runBlocking<Unit> {
        val r = service(FakeRepo(), keyed = false).assess(command())
        assertThat(r.newPayee).isNull()
        assertThat(r.assessment.reasons).contains(McpRiskReason.PAYEE_UNKNOWN)
    }

    @Test
    fun `the same proposal is decided once and counted once`() = runBlocking<Unit> {
        val repo = FakeRepo()
        val id = UUID.randomUUID()
        val first = service(repo).assess(command(id))
        val second = service(repo, known = setOf("cp2:k1:${payee.value}")).assess(command(id))
        assertThat(second).isEqualTo(first)
        assertThat(recorded).hasSize(1)
    }

    @Test
    fun `earlier proposals of the party in 24h raise the burst reasons`() = runBlocking<Unit> {
        val repo = FakeRepo()
        val svc = service(repo)
        repeat(4) { svc.assess(command()) }
        val fifth = svc.assess(command())
        assertThat(fifth.assessment.reasons).contains(McpRiskReason.PROPOSAL_BURST, McpRiskReason.NEW_PAYEE_BURST)
    }
}
