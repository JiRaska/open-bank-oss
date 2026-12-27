// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sepainstant.infrastructure.client

import com.openbank.libs.domain.money.Money
import com.openbank.sepainstant.application.port.out.PaymentLimitAnswer
import com.openbank.sepainstant.application.port.out.PaymentLimitSettlement
import com.openbank.sepainstant.domain.model.SctInstPayment
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.smallrye.mutiny.Uni
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID

class PaymentLimitClientTest {

    private val http = mockk<PaymentLimitRestClient>()
    private val client = PaymentLimitClient(http, enabled = true, schemeSubmissionEnabled = true)
    private val account = UUID.randomUUID()
    private val id = UUID.randomUUID()
    private val payment = mockk<SctInstPayment> {
        every { paymentId } returns this@PaymentLimitClientTest.id
        every { debtorAccountId } returns account
        every { amount } returns Money.of("12.34", "EUR")
        every { currency } returns "EUR"
    }

    @Test
    fun `disabled makes no HTTP calls and enforces the dispatch prerequisite`() {
        val disabled = PaymentLimitClient(http, enabled = false, schemeSubmissionEnabled = false)

        assertThat(disabled.reserve(payment).await().atMost(DEADLINE)).isEqualTo(PaymentLimitAnswer.BYPASSED)
        disabled.settle(payment, PaymentLimitSettlement.CONFIRM).await().atMost(DEADLINE)
        verify(exactly = 0) { http.reserve(any(), any(), any()) }
        verify(exactly = 0) { http.confirm(any(), any(), any()) }
        assertThatThrownBy { PaymentLimitClient(http, enabled = true, schemeSubmissionEnabled = false) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the reserved payment must match the request and its account`() {
        every { http.reserve(account, id.toString(), any()) } returnsMany listOf(
            Uni.createFrom().item(LimitReservationResponse(id, account, "RESERVED")),
            Uni.createFrom().item(LimitReservationResponse(UUID.randomUUID(), account, "RESERVED")),
            Uni.createFrom().item(LimitReservationResponse(id, UUID.randomUUID(), "RESERVED")),
            Uni.createFrom().item(LimitReservationResponse(id, account, "RELEASED")),
            Uni.createFrom().item(LimitReservationResponse(id, account, "CONFIRMED")),
            Uni.createFrom().failure<LimitReservationResponse>(IllegalStateException("no reply")),
        )

        assertThat(client.reserve(payment).await().atMost(DEADLINE)).isEqualTo(PaymentLimitAnswer.RESERVED)
        repeat(INVALID_REPLIES) {
            assertThat(client.reserve(payment).await().atMost(DEADLINE)).isEqualTo(PaymentLimitAnswer.UNAVAILABLE)
        }
    }

    @Test
    fun `a failed confirmation cannot release capacity or change the payment verdict`() {
        every { http.confirm(account, id.toString(), id) } returns
            Uni.createFrom().failure(IllegalStateException("lost reply"))

        client.settle(payment, PaymentLimitSettlement.CONFIRM).await().atMost(DEADLINE)

        verify(exactly = 0) { http.release(any(), any(), any()) }
    }

    private companion object {
        const val INVALID_REPLIES = 5
        val DEADLINE: Duration = Duration.ofSeconds(2)
    }
}
