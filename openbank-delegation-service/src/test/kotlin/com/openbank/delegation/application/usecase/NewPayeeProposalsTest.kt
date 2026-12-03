// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.application.usecase

import com.openbank.delegation.domain.model.OwnAccountTransferProposalPayload
import com.openbank.delegation.domain.model.PaymentProposal
import com.openbank.delegation.domain.model.PaymentProposalInstruction
import com.openbank.delegation.domain.model.PaymentProposalOperationType
import com.openbank.delegation.domain.model.PaymentProposalPayload
import com.openbank.delegation.domain.model.PaymentProposalStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

class NewPayeeProposalsTest {

    private val now = OffsetDateTime.parse("2026-12-03T10:00:00Z")
    private val party = UUID.randomUUID()
    private val account = UUID.randomUUID()

    private fun proposal(hoursAgo: Long, payload: PaymentProposalInstruction): PaymentProposal {
        val id = UUID.randomUUID()
        val created = now.minusHours(hoursAgo)
        return PaymentProposal(
            id = id,
            partyId = party,
            grantId = UUID.randomUUID(),
            mcpClientId = "client-a",
            payload = payload,
            payloadSha256 = PaymentProposal.canonicalSha256(id, party, payload),
            status = PaymentProposalStatus.PENDING,
            createdAt = created,
            expiresAt = created.plusHours(1),
        )
    }

    private fun toIban(iban: String) = PaymentProposalPayload(
        operationType = PaymentProposalOperationType.SEPA_PAYMENT,
        debtorAccountId = account,
        creditorIban = iban,
        creditorName = "Payee",
        amount = BigDecimal("10.00"),
        currency = "EUR",
    )

    @Test
    fun `counts recent payees not seen in older proposals; own-account transfers never count`() {
        val recent = listOf(
            proposal(48, toIban("CZ6508000000192000145399")),
            proposal(2, toIban("CZ6508000000192000145399")), // a payee already seen
            proposal(1, toIban("DE89370400440532013000")),
            proposal(1, toIban("FR1420041010050500013M02606")),
            proposal(1, OwnAccountTransferProposalPayload(account, UUID.randomUUID(), BigDecimal("5.00"), "EUR")),
        )
        assertThat(newPayeeProposalsLast24h(recent, now)).isEqualTo(2)
    }

    @Test
    fun `nothing recent is zero`() {
        assertThat(newPayeeProposalsLast24h(listOf(proposal(30, toIban("DE89370400440532013000"))), now)).isZero()
    }
}
