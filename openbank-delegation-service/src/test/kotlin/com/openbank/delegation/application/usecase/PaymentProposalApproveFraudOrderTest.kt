// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.MandateCheckedApproval
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalLimits
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalHashMismatchException
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStateException
import com.openbank.delegation.domain.model.PaymentProposalStatus
import com.openbank.delegation.domain.model.ProposalFraudEvidence
import com.openbank.libs.fincrime.FraudVerdict
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class PaymentProposalApproveFraudOrderTest {

    private val instant = Instant.parse("2026-12-08T10:00:00Z")
    private val now = OffsetDateTime.ofInstant(instant, ZoneOffset.UTC)
    private val party = UUID.randomUUID()
    private val fraud = mockk<ProposalFraudAssessmentPort>()
    private val proposals = mockk<PaymentProposalRepository>()
    private val grants = mockk<DelegationRepository>()
    private val evidence = ProposalFraudEvidence.Assessed(
        FraudVerdict.ALLOW,
        "v4",
        FraudVerdict.REVIEW,
        60,
        listOf("NEW_PAYEE", "AMOUNT_BAND_HIGH", "HASTY_APPROVAL"),
        "mcp-channel-rules-v1",
    )
    private val service = PaymentProposalService(
        proposals,
        grants,
        mockk(),
        mockk(),
        mockk(relaxed = true),
        Clock.fixed(instant, ZoneOffset.UTC),
        Duration.ofHours(24),
        ProposalLimits(10, 20),
    ).also {
        it.suspensions = mockk { coEvery { isSuspended(any()) } returns false }
        it.fraudAssessments = fraud
    }

    private fun proposal(status: PaymentProposalStatus = PaymentProposalStatus.PENDING): PaymentProposal {
        val id = UUID.randomUUID()
        val payload = PaymentProposalPayload(
            operationType = PaymentProposalOperationType.SEPA_PAYMENT,
            debtorAccountId = UUID.randomUUID(),
            creditorIban = "DE89370400440532013000",
            creditorName = "Payee",
            amount = BigDecimal("12.00"),
            currency = "EUR",
        )
        val grant = mockk<DelegationGrant>()
        every { grant.isActiveOn(now) } returns true
        return PaymentProposal(
            id = id,
            partyId = party,
            grantId = UUID.randomUUID(),
            mcpClientId = "client-a",
            payload = payload,
            payloadSha256 = PaymentProposal.canonicalSha256(id, party, payload),
            status = status,
            createdAt = now.minusHours(1),
            expiresAt = now.plusHours(1),
            decidedAt = if (status == PaymentProposalStatus.PENDING) null else now.minusMinutes(1),
            fraudEvidence = if (status == PaymentProposalStatus.APPROVED) evidence else null,
        ).also {
            coEvery { proposals.findById(it.id) } returns it
            coEvery { grants.findById(it.grantId) } returns grant
        }
    }

    @Test
    fun `wrong hash is refused before fraud can receive the payee`() {
        val proposal = proposal()

        assertThatThrownBy { runBlocking { service.approve(proposal.id, party, "0".repeat(64)) } }
            .isInstanceOf(PaymentProposalHashMismatchException::class.java)
        coVerify(exactly = 0) { fraud.assess(any(), any()) }
        coVerify(exactly = 0) { proposals.approveWithinMandate(any(), any(), any(), any()) }
    }

    @Test
    fun `expiry is refused before fraud can receive the payee`() {
        val proposal = proposal()
        coEvery { proposals.findById(proposal.id) } returns proposal.copy(expiresAt = now)

        assertThatThrownBy { runBlocking { service.approve(proposal.id, party, proposal.payloadSha256) } }
            .isInstanceOf(PaymentProposalStateException::class.java)
        coVerify(exactly = 0) { fraud.assess(any(), any()) }
    }

    @Test
    fun `fraud completes before the mandate transaction and enters its only transition`(): Unit = runBlocking {
        val proposal = proposal()
        val calls = mutableListOf<String>()
        coEvery { fraud.assess(proposal, now) } answers {
            calls += "fraud"
            evidence
        }
        coEvery { proposals.approveWithinMandate(proposal.id, any(), any(), any()) } answers {
            calls += "approval"
            val transition = fourthArg<(PaymentProposal) -> PaymentProposal>()
            MandateCheckedApproval(transition(proposal))
        }

        val result = service.approve(proposal.id, party, proposal.payloadSha256)

        assertThat(calls).containsExactly("fraud", "approval")
        assertThat(result.proposal.fraudEvidence).isEqualTo(evidence)
        coVerify(exactly = 1) { proposals.approveWithinMandate(proposal.id, any(), any(), any()) }
        coVerify(exactly = 0) { proposals.transition(any(), any(), any()) }
    }

    @Test
    fun `approved retry returns stored evidence without another fraud call`(): Unit = runBlocking {
        val proposal = proposal(PaymentProposalStatus.APPROVED)
        coEvery { proposals.requireClientActive(proposal.id) } returns Unit
        coEvery { proposals.checkedMandate(proposal.id) } returns MandateCheckedApproval(proposal)

        val result = service.approve(proposal.id, party, proposal.payloadSha256)

        assertThat(result.proposal.fraudEvidence).isEqualTo(evidence)
        coVerify(exactly = 0) { fraud.assess(any(), any()) }
        coVerify(exactly = 0) { proposals.approveWithinMandate(any(), any(), any(), any()) }
    }
}
