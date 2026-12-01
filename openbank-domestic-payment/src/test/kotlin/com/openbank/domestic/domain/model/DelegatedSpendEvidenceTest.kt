// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.model

import com.openbank.domestic.domain.event.toFinalizedAbsentEvent
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

class DelegatedSpendEvidenceTest {
    private val createdAt = Instant.parse("2026-11-29T08:00:00.123456789Z")

    @Test
    fun `reservation snapshot and bound lifecycle expose every immutable field`() {
        val snapshot = reservation()
        val boundAt = Instant.parse("2026-11-29T08:05:00Z")
        val paymentId = UUID.fromString("00000000-0000-0000-0000-000000000310")
        val binding = DelegatedSpendBinding(
            snapshot = snapshot,
            bindingState = DelegatedSpendBindingState.BOUND,
            paymentId = paymentId,
            observedAt = boundAt,
            boundAt = boundAt,
            finalizedAt = null,
            updatedAt = boundAt,
        )

        assertThat(snapshot.resourceType).isEqualTo("ACCOUNT")
        assertThat(snapshot.currency).isEqualTo("CZK")
        assertThat(snapshot.idempotencyKeyHash).isEqualTo("a".repeat(64))
        assertThat(snapshot.operationType).isEqualTo("DOMESTIC_PAYMENT")
        assertThat(snapshot.schemaVersion).isEqualTo(1)
        assertThat(snapshot.aggregateType).isEqualTo("DelegationSpendReservation")
        assertThat(snapshot.sourceService).isEqualTo("delegation-service")
        assertThat(binding.paymentId).isEqualTo(paymentId)
        assertThat(binding.boundAt).isEqualTo(boundAt)
        assertThat(binding.bindingState).isEqualTo(DelegatedSpendBindingState.BOUND)
    }

    @Test
    fun `finalized-absent event preserves reservation identity money and ordering evidence`() {
        val finalizedAt = Instant.parse("2026-11-29T09:00:00Z")
        val binding = DelegatedSpendBinding(
            snapshot = reservation(),
            bindingState = DelegatedSpendBindingState.FINALIZED_ABSENT,
            paymentId = null,
            observedAt = finalizedAt,
            boundAt = null,
            finalizedAt = finalizedAt,
            updatedAt = finalizedAt,
        )

        val event = binding.toFinalizedAbsentEvent()

        assertThat(binding.finalizedAt).isEqualTo(finalizedAt)
        assertThat(event.reservationId).isEqualTo(binding.snapshot.reservationId)
        assertThat(event.delegationId).isEqualTo(binding.snapshot.delegationId)
        assertThat(event.grantorPartyId).isEqualTo(binding.snapshot.grantorPartyId)
        assertThat(event.granteePartyId).isEqualTo(binding.snapshot.granteePartyId)
        assertThat(event.resourceType).isEqualTo("ACCOUNT")
        assertThat(event.resourceId).isEqualTo(binding.snapshot.resourceId)
        assertThat(event.operationType).isEqualTo("DOMESTIC_PAYMENT")
        assertThat(event.amount).isEqualByComparingTo(BigDecimal("125.00"))
        assertThat(event.currency).isEqualTo("CZK")
        assertThat(event.idempotencyKeyHash).isEqualTo("a".repeat(64))
        assertThat(event.reservationState).isEqualTo("RESERVED")
        assertThat(event.reservationVersion).isEqualTo(1)
        assertThat(event.finalizedAt).isEqualTo(finalizedAt)
        assertThat(event.occurredAt).isEqualTo(finalizedAt)
        assertThat(event.eventType).isEqualTo("DELEGATED_SPEND_FINALIZED_ABSENT")
        assertThat(event.sourceService).isEqualTo("domestic-payment")
        assertThat(event.version).isEqualTo(1)
    }

    @Test
    fun `reservation rejects zero amount at the exact positivity boundary`() {
        assertThatThrownBy { reservation().copy(amount = BigDecimal.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("Reservation amount must be positive")
        assertThat(reservation().copy(amount = BigDecimal("0.01")).amount)
            .isEqualByComparingTo(BigDecimal("0.01"))
    }

    private fun reservation() = DelegatedSpendReservationSnapshot(
        eventId = UUID.fromString("00000000-0000-0000-0000-000000000301"),
        reservationId = UUID.fromString("00000000-0000-0000-0000-000000000302"),
        delegationId = UUID.fromString("00000000-0000-0000-0000-000000000303"),
        grantorPartyId = UUID.fromString("00000000-0000-0000-0000-000000000304"),
        granteePartyId = UUID.fromString("00000000-0000-0000-0000-000000000305"),
        resourceType = "ACCOUNT",
        resourceId = UUID.fromString("00000000-0000-0000-0000-000000000306"),
        amount = BigDecimal("125.00"),
        currency = "CZK",
        idempotencyKeyHash = "a".repeat(64),
        operationType = "DOMESTIC_PAYMENT",
        reservationState = DelegatedSpendReservationState.RESERVED,
        reservationVersion = 1,
        schemaVersion = 1,
        aggregateType = "DelegationSpendReservation",
        sourceService = "delegation-service",
        createdAt = createdAt,
        settledAt = null,
        occurredAt = createdAt,
    )
}
