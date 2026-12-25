// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.customeredge.application.port.out.BusinessSigningPort
import com.openbank.customeredge.application.port.out.SigningReply
import com.openbank.customeredge.domain.model.CustomerIdentity
import com.openbank.customeredge.infrastructure.rest.BusinessPaymentApprovals
import com.openbank.customeredge.infrastructure.rest.DomesticApprovalSubmission
import com.openbank.customeredge.infrastructure.rest.HeldPayment
import com.openbank.customeredge.infrastructure.rest.PaymentRail
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

/** An amount no co-signer could ever sign is refused before the initiator's challenge is spent. */
class HeldPaymentAmountTest {
    private val company = UUID.randomUUID()
    private val customer = CustomerIdentity(company, UUID.randomUUID())
    private val signing = mockk<BusinessSigningPort> {
        every { evaluate(company, any()) } returns SigningReply(OK, """{"required":2}""")
        every { claimDomesticSubmission(company, any()) } returns SigningReply(OK, """{"mode":"DIRECT"}""")
        every { createApproval(company, any()) } returns
            SigningReply(CREATED, """{"id":"${UUID.randomUUID()}","required":2}""")
    }
    private val approvals =
        BusinessPaymentApprovals(signing, mockk(), ObjectMapper(), mockk(relaxed = true), enforce = true)
    private var spent = 0

    private fun hold(amount: String, currency: String): Int {
        val payment = HeldPayment(
            rail = PaymentRail.SWIFT,
            amount = amount,
            currency = currency,
            creditor = "DE89370400440532013000",
            creditorName = "Supplier",
            reference = null,
            debtorAccountId = UUID.randomUUID().toString(),
            railRequest = "{}",
        )
        val answer = approvals.hold(customer, payment, UUID.randomUUID().toString()) {
            spent++
            null
        }
        return requireNotNull(answer).status
    }

    @Test
    fun `an amount with more than two decimals is refused and nothing is spent`() {
        listOf("1.234" to "KWD", "10.005" to "EUR", "1000.001" to "JPY").forEach { (amount, currency) ->
            assertThat(hold(amount, currency)).`as`(amount).isEqualTo(BAD_REQUEST)
        }
        assertThat(spent).isZero()
        verify(exactly = 0) { signing.createApproval(any(), any()) }
    }

    @Test
    fun `an amount with a signed form is held in every notation`() {
        val amounts = listOf("1284" to "CZK", "1284.0" to "CZK", "1284.5" to "EUR", "1.230" to "KWD", "1000" to "JPY")
        amounts.forEach { (amount, currency) -> assertThat(hold(amount, currency)).`as`(amount).isEqualTo(ACCEPTED) }
        assertThat(spent).isEqualTo(amounts.size)
    }

    private fun routeDomestic(amount: String) = approvals.routeDomestic(
        customer,
        HeldPayment(
            rail = PaymentRail.DOMESTIC,
            amount = amount,
            currency = "CZK",
            creditor = "CZ6508000000192000145399",
            creditorName = "Supplier",
            reference = null,
            debtorAccountId = UUID.randomUUID().toString(),
            railRequest = "{}",
        ),
        UUID.randomUUID().toString(),
        DomesticApprovalSubmission("a".repeat(DIGEST_CHARS), "b".repeat(DIGEST_CHARS)),
    ) {
        spent++
        null
    }

    @Test
    fun `a refused domestic amount leaves its submission key unclaimed`() {
        val refused = requireNotNull(routeDomestic("10.005"))

        assertThat(refused.status).isEqualTo(BAD_REQUEST)
        assertThat(refused.entity.toString()).contains("AMOUNT_SCALE_EXCEEDED")
        assertThat(spent).isZero()
        verify(exactly = 0) { signing.claimDomesticSubmission(any(), any()) }

        assertThat(routeDomestic("10.05")).isNull()
        verify(exactly = 1) { signing.claimDomesticSubmission(company, any()) }
    }

    private companion object {
        const val DIGEST_CHARS = 64
        const val OK = 200
        const val CREATED = 201
        const val ACCEPTED = 202
        const val BAD_REQUEST = 400
    }
}
