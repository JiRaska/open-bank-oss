// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.client

import com.openbank.domestic.application.port.out.PaymentLimitAnswer
import com.openbank.domestic.application.port.out.PaymentLimitSettlement
import com.openbank.domestic.domain.model.DomesticPayment
import com.openbank.libs.domain.money.Money
import io.mockk.every
import io.mockk.mockk
import io.smallrye.mutiny.Uni
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID

class PaymentLimitClientTest {
    private val http = mockk<PaymentLimitRestClient>()
    private val client = PaymentLimitClient(http)
    private val account = UUID.randomUUID()
    private val paymentId = UUID.randomUUID()
    private val payment = mockk<DomesticPayment> {
        every { id } returns paymentId
        every { debtorAccountId } returns account
        every { amount } returns Money.of("12.34", "CZK")
        every { currency } returns "CZK"
    }

    @Test
    fun `dispatch needs an open reservation for this payment and debtor account`(): Unit = runBlocking {
        val expected = PaymentLimitReservationDto(paymentId, account, "RESERVED")
        every { http.reserve(account, paymentId.toString(), any()) } returns Uni.createFrom().item(expected)
        assertThat(client.reserve(payment)).isEqualTo(PaymentLimitAnswer.RESERVED)

        for (invalid in mismatches(expected) + expected.copy(state = "CONFIRMED") + expected.copy(state = "RELEASED")) {
            every { http.reserve(account, paymentId.toString(), any()) } returns Uni.createFrom().item(invalid)
            assertThat(client.reserve(payment)).isEqualTo(PaymentLimitAnswer.UNAVAILABLE)
        }
    }

    @Test
    fun `a confirmation must identify the reservation and its confirmed state`(): Unit = runBlocking {
        val expected = PaymentLimitReservationDto(paymentId, account, "CONFIRMED")
        every { http.confirm(account, paymentId.toString(), paymentId) } returns Uni.createFrom().item(expected)
        assertThat(client.confirm(payment)).isEqualTo(PaymentLimitSettlement.DONE)

        for (invalid in mismatches(expected) + expected.copy(state = "RELEASED")) {
            every { http.confirm(account, paymentId.toString(), paymentId) } returns Uni.createFrom().item(invalid)
            assertThat(client.confirm(payment)).isEqualTo(PaymentLimitSettlement.FAILED)
        }
    }

    @Test
    fun `a release must identify the reservation and its released state`(): Unit = runBlocking {
        val expected = PaymentLimitReservationDto(paymentId, account, "RELEASED")
        every { http.release(account, paymentId.toString(), paymentId) } returns Uni.createFrom().item(expected)
        assertThat(client.release(payment)).isEqualTo(PaymentLimitSettlement.DONE)

        for (invalid in mismatches(expected) + expected.copy(state = "CONFIRMED")) {
            every { http.release(account, paymentId.toString(), paymentId) } returns Uni.createFrom().item(invalid)
            assertThat(client.release(payment)).isEqualTo(PaymentLimitSettlement.FAILED)
        }
    }

    private fun mismatches(expected: PaymentLimitReservationDto) = listOf(
        expected.copy(paymentId = UUID.randomUUID()),
        expected.copy(accountId = UUID.randomUUID()),
        expected.copy(paymentId = null),
        expected.copy(accountId = null),
        expected.copy(state = null),
        expected.copy(state = "RESERVED_PENDING"),
    )
}
