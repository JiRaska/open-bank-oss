// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.sepa.infrastructure.persistence.repository

import com.openbank.libs.domain.money.Money
import com.openbank.sepa.domain.model.SepaPayment
import com.openbank.sepa.domain.model.SepaPaymentStatus
import com.openbank.sepa.domain.model.SepaPaymentType
import com.openbank.sepa.infrastructure.persistence.mapper.toDomain
import com.openbank.sepa.infrastructure.persistence.mapper.toEntity
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.util.UUID

class HeldPaymentPersistenceTest {

    @Test
    fun `a payment released from a hold is tracked like one that was never held`() {
        for (from in listOf(SepaPaymentStatus.RECEIVED, SepaPaymentStatus.HELD)) {
            val payment = payment(from)
            val row = payment.toEntity()
            val validated = payment.transitionTo(SepaPaymentStatus.VALIDATED, clock = Clock.systemUTC())
            row.applySchemeDispatch(validated, answer = null)
            assertThat(row.schemeDispatchTracked).describedAs("$from").isTrue()
        }
    }

    @Test
    fun `the start of a hold survives the row`() {
        val held = payment(SepaPaymentStatus.HELD)
        assertThat(held.toEntity().toDomain().heldAt).isEqualTo(held.heldAt).isNotNull()
    }

    private fun payment(status: SepaPaymentStatus): SepaPayment {
        val now = Instant.parse("2027-01-01T00:00:00Z")
        return SepaPayment(
            id = UUID.randomUUID(), idempotencyKey = "held", type = SepaPaymentType.SCT, status = status,
            debtorAccountId = UUID.randomUUID(), debtorIban = "DE89370400440532013000", debtorName = "Synthetic payer",
            creditorIban = "FR1420041010050500013M02606", creditorName = "Synthetic payee", creditorBic = null,
            amount = Money.of("42.50", "EUR"), remittanceInfo = null, endToEndId = "held", rejectReason = null,
            rejectDetail = null, submittedAt = null, completedAt = null, createdAt = now, updatedAt = now,
            heldAt = now.takeIf { status == SepaPaymentStatus.HELD },
        )
    }
}
