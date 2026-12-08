// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class SpendReservationLifecycleEvidenceTest {
    private val now = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 0, ZoneOffset.UTC)
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000741")

    private fun money(value: String) = Money(BigDecimal(value), CurrencyCode("CZK"))

    private fun reservation(
        idempotencyKey: String = "reservation-42",
        operationType: SpendReservationOperationType = SpendReservationOperationType.UNSPECIFIED,
        state: SpendReservationState = SpendReservationState.RESERVED,
        amount: Money = money("125.50"),
    ) = SpendReservation(
        id = UUID.fromString("00000000-0000-0000-0000-000000000742"),
        grantId = grantId,
        amount = amount,
        idempotencyKey = idempotencyKey,
        operationType = operationType,
        state = state,
        createdAt = now,
        settledAt = if (state == SpendReservationState.RESERVED) null else now.plusSeconds(1),
    )

    @Test
    fun `idempotency key limits are inclusive per operation and measured in Unicode code points`() {
        assertThatCode {
            validateSpendReservationIdempotencyKey("k".repeat(200), SpendReservationOperationType.UNSPECIFIED)
            validateSpendReservationIdempotencyKey(
                "k".repeat(128),
                SpendReservationOperationType.DOMESTIC_PAYMENT,
            )
            validateSpendReservationIdempotencyKey("ě".repeat(200), SpendReservationOperationType.UNSPECIFIED)
        }.doesNotThrowAnyException()

        assertThatThrownBy {
            validateSpendReservationIdempotencyKey("k".repeat(201), SpendReservationOperationType.UNSPECIFIED)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("200")
        assertThatThrownBy {
            validateSpendReservationIdempotencyKey("k".repeat(129), SpendReservationOperationType.DOMESTIC_PAYMENT)
        }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining("128")
        assertThatThrownBy { reservation(idempotencyKey = " ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { reservation(idempotencyKey = "k".repeat(201)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `reservation requires positive money and a consistent settlement timestamp`() {
        assertThatThrownBy { reservation(amount = money("0.00")) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("positive")
        assertThatThrownBy { reservation(state = SpendReservationState.CONFIRMED).copy(settledAt = null) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { reservation().copy(settledAt = now) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `reserved and confirmed consume headroom while released returns it`() {
        val reserved = reservation()
        val confirmed = reserved.confirm(now.plusSeconds(10))
        val released = reserved.release(now.plusSeconds(20))

        assertThat(reserved.countsTowardCeilings).isTrue()
        assertThat(reserved.settledAt).isNull()
        assertThat(confirmed.state).isEqualTo(SpendReservationState.CONFIRMED)
        assertThat(confirmed.settledAt).isEqualTo(now.plusSeconds(10))
        assertThat(confirmed.countsTowardCeilings).isTrue()
        assertThat(released.state).isEqualTo(SpendReservationState.RELEASED)
        assertThat(released.settledAt).isEqualTo(now.plusSeconds(20))
        assertThat(released.countsTowardCeilings).isFalse()
    }

    @Test
    fun `terminal and repeated transitions cannot reopen or settle a reservation twice`() {
        val reserved = reservation()
        val confirmed = reserved.confirm(now.plusSeconds(10))
        val released = reserved.release(now.plusSeconds(20))

        assertThatThrownBy { confirmed.confirm(now.plusSeconds(30)) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { confirmed.release(now.plusSeconds(30)) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { released.confirm(now.plusSeconds(30)) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { released.release(now.plusSeconds(30)) }
            .isInstanceOf(IllegalStateException::class.java)
    }
}
