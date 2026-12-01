// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.domain.event

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.util.UUID

class SctInstEventsTest {

    private val paymentId = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val occurredAt = OffsetDateTime.parse("2026-01-01T10:15:30Z")

    @Test
    fun `submitted event preserves every payment and audit attribution field`() {
        val event = SctInstPaymentSubmitted(
            paymentId = paymentId,
            debtorIban = "DE89370400440532013000",
            creditorIban = "FR7630006000011234567890189",
            amount = BigDecimal("123.45"),
            currency = "EUR",
            endToEndId = "E2E-123",
            occurredAt = occurredAt,
        )

        assertThat(event.paymentId).isEqualTo(paymentId)
        assertThat(event.debtorIban).isEqualTo("DE89370400440532013000")
        assertThat(event.creditorIban).isEqualTo("FR7630006000011234567890189")
        assertThat(event.amount).isEqualByComparingTo("123.45")
        assertThat(event.currency).isEqualTo("EUR")
        assertThat(event.endToEndId).isEqualTo("E2E-123")
        assertThat(event.occurredAt).isEqualTo(occurredAt)
        assertThat(event.sourceService).isEqualTo("sepa-instant")
    }

    @Test
    fun `rejected event keeps the reason used by downstream consumers`() {
        val event = SctInstPaymentRejected(paymentId, "AC01", occurredAt)

        assertThat(event.reason).isEqualTo("AC01")
        assertThat(event.paymentId).isEqualTo(paymentId)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
        assertThat(event.sourceService).isEqualTo("sepa-instant")
    }
}
