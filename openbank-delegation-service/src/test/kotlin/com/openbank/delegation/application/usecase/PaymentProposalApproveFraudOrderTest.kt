// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.application.port.out.DelegationRepository
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.application.port.out.ProposalFraudAssessmentPort
import com.openbank.delegation.application.port.out.ProposalLimits
import com.openbank.delegation.domain.model.FraudVerdictMode
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalHashMismatchException
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStateException
import com.openbank.delegation.domain.model.PaymentProposalStatus
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Review fix: an approval that cannot happen (wrong hash, expired) is refused BEFORE fraud-service
 * is called, so the payee IBAN never leaves this service for it.
 */
class PaymentProposalApproveFraudOrderTest {

    private val now = Instant.parse("2026-12-03T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val party = UUID.randomUUID()
    private val fraudPort = mockk<ProposalFraudAssessmentPort>()
    private val proposals = mockk<PaymentProposalRepository>()
    private val grants = mockk<DelegationRepository>()

    private val service = PaymentProposalService(
        proposals,
        grants,
        mockk(),
        mockk(),
        mockk(relaxed = true),
        clock,
        Duration.ofHours(24),
        ProposalLimits(10, 20),
    ).also {
        it.fraudGate = ProposalFraudGate(fraudPort, { _, _ -> }, FraudVerdictMode.SHADOW, Duration.ofMillis(200))
    }

    private fun proposal(expiresIn: Duration): PaymentProposal {
        val id = UUID.randomUUID()
        val payload = PaymentProposalPayload(
            operationType = PaymentProposalOperationType.SEPA_PAYMENT,
            debtorAccountId = UUID.randomUUID(),
            creditorIban = "CZ6508000000192000145399",
            creditorName = "Payee",
            amount = BigDecimal("12.00"),
            currency = "EUR",
        )
        val created = OffsetDateTime.ofInstant(now, ZoneOffset.UTC).minusHours(1)
        return PaymentProposal(
            id = id,
            partyId = party,
            grantId = UUID.randomUUID(),
            mcpClientId = "client-a",
            payload = payload,
            payloadSha256 = PaymentProposal.canonicalSha256(id, party, payload),
            status = PaymentProposalStatus.PENDING,
            createdAt = created,
            expiresAt = OffsetDateTime.ofInstant(now, ZoneOffset.UTC).plus(expiresIn),
        ).also {
            coEvery { proposals.findById(it.id) } returns it
            coEvery { grants.findById(it.grantId) } returns null
        }
    }

    @Test
    fun `a wrong hash is refused without calling fraud-service`() {
        val p = proposal(Duration.ofHours(1))
        // An inactive grant makes reconcileGrant reject it; stub the transition so get() returns it unchanged.
        coEvery { proposals.transition(p.id, any()) } returns p
        assertThatThrownBy { runBlocking { service.approve(p.id, party, "0".repeat(64)) } }
            .isInstanceOf(PaymentProposalHashMismatchException::class.java)
        coVerify(exactly = 0) { fraudPort.assess(any()) }
    }

    @Test
    fun `an expired proposal is refused without calling fraud-service`() {
        val p = proposal(Duration.ofHours(-1).plusMinutes(30))
        coEvery { proposals.transition(p.id, any()) } returns p
        assertThatThrownBy { runBlocking { service.approve(p.id, party, p.payloadSha256) } }
            .isInstanceOf(PaymentProposalStateException::class.java)
        coVerify(exactly = 0) { fraudPort.assess(any()) }
    }
}
