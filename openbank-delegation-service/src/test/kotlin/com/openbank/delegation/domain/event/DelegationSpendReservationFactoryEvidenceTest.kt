// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.event

import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationGrant
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.delegation.domain.model.SpendReservation
import com.openbank.delegation.domain.model.SpendReservationOperationType
import com.openbank.delegation.domain.model.SpendReservationState
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

class DelegationSpendReservationFactoryEvidenceTest {
    private val reservationId = UUID.fromString("00000000-0000-0000-0000-000000000771")
    private val grantId = UUID.fromString("00000000-0000-0000-0000-000000000772")
    private val grantorId = UUID.fromString("00000000-0000-0000-0000-000000000773")
    private val granteeId = UUID.fromString("00000000-0000-0000-0000-000000000774")
    private val accountId = UUID.fromString("00000000-0000-0000-0000-000000000775")
    private val createdAt = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 123456789, ZoneOffset.UTC)
    private val canonicalCreatedAt = OffsetDateTime.of(2026, 11, 29, 12, 0, 0, 123456000, ZoneOffset.UTC)
    private val money = Money(BigDecimal("1250.00"), CurrencyCode("CZK"))

    private val grant = DelegationGrant(
        id = grantId,
        grantorPartyId = grantorId,
        granteePartyId = granteeId,
        resourceType = DelegationResourceType.ACCOUNT,
        resourceId = accountId,
        capabilities = setOf(DelegationCapability.ACCOUNT_INITIATE_PAYMENT),
        validFrom = createdAt.minusDays(1),
        validTo = createdAt.plusDays(1),
        createdAt = createdAt.minusDays(1),
        updatedAt = createdAt,
    )

    private fun reservation() = SpendReservation(
        id = reservationId,
        grantId = grantId,
        amount = money,
        idempotencyKey = "domestic-payment-42",
        operationType = SpendReservationOperationType.DOMESTIC_PAYMENT,
        createdAt = createdAt,
    )

    @Test
    fun `reserved snapshot carries full state and microsecond-canonical creation time`() {
        val event = DelegationSpendReservationStateChanged.from(reservation(), grant)

        assertThat(event.aggregateId).isEqualTo(reservationId)
        assertThat(event.reservationId).isEqualTo(reservationId)
        assertThat(event.delegationId).isEqualTo(grantId)
        assertThat(event.grantorPartyId).isEqualTo(grantorId)
        assertThat(event.granteePartyId).isEqualTo(granteeId)
        assertThat(event.resourceType).isEqualTo(DelegationResourceType.ACCOUNT)
        assertThat(event.resourceId).isEqualTo(accountId)
        assertThat(event.amount).isEqualByComparingTo("1250.00")
        assertThat(event.currency).isEqualTo("CZK")
        assertThat(event.idempotencyKeyHash)
            .isEqualTo(DelegationSpendReservationStateChanged.hashIdempotencyKey("domestic-payment-42"))
        assertThat(event.operationType).isEqualTo(SpendReservationOperationType.DOMESTIC_PAYMENT)
        assertThat(event.state).isEqualTo(SpendReservationState.RESERVED)
        assertThat(event.reservationVersion).isEqualTo(1)
        assertThat(event.createdAt).isEqualTo(canonicalCreatedAt)
        assertThat(event.settledAt).isNull()
        assertThat(event.occurredAt).isEqualTo(canonicalCreatedAt.toInstant())
        assertThat(event.aggregateType).isEqualTo("DelegationSpendReservation")
        assertThat(event.eventType).isEqualTo("DelegationSpendReservationStateChanged")
        assertThat(event.version).isEqualTo(1)
        assertThat(event.sourceService).isEqualTo("delegation-service")
    }

    @Test
    fun `confirmed and released snapshots are terminal version two with exact settlement evidence`() {
        val confirmedAt = createdAt.plusSeconds(10)
        val releasedAt = createdAt.plusSeconds(20)
        val confirmed = DelegationSpendReservationStateChanged.from(reservation().confirm(confirmedAt), grant)
        val released = DelegationSpendReservationStateChanged.from(reservation().release(releasedAt), grant)

        assertThat(confirmed.state).isEqualTo(SpendReservationState.CONFIRMED)
        assertThat(confirmed.reservationVersion).isEqualTo(2)
        assertThat(confirmed.settledAt).isEqualTo(confirmedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS))
        assertThat(confirmed.occurredAt)
            .isEqualTo(confirmedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS).toInstant())
        assertThat(released.state).isEqualTo(SpendReservationState.RELEASED)
        assertThat(released.reservationVersion).isEqualTo(2)
        assertThat(released.settledAt).isEqualTo(releasedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS))
        assertThat(released.occurredAt)
            .isEqualTo(releasedAt.truncatedTo(java.time.temporal.ChronoUnit.MICROS).toInstant())
    }

    @Test
    fun `snapshot factory refuses a reservation attached to another grant`() {
        val otherGrant = grant.copy(id = UUID.fromString("00000000-0000-0000-0000-000000000776"))

        assertThatThrownBy { DelegationSpendReservationStateChanged.from(reservation(), otherGrant) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("belongs to")
    }

    @Test
    fun `legacy reservation events retain their aggregate type and schema version`() {
        val occurredAt = Instant.parse("2026-11-29T12:00:00Z")
        val settledAt = OffsetDateTime.ofInstant(occurredAt, ZoneOffset.UTC)
        val eventMoney = EventMoney(BigDecimal("1250.00"), "CZK")
        val reserved = SpendReserved(
            aggregateId = grantId,
            reservationId = reservationId,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            amount = eventMoney,
            idempotencyKey = "domestic-payment-42",
            occurredAt = occurredAt,
        )
        val confirmed = SpendConfirmed(
            aggregateId = grantId,
            reservationId = reservationId,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            amount = eventMoney,
            settledAt = settledAt,
            occurredAt = occurredAt,
        )
        val released = SpendReleased(
            aggregateId = grantId,
            reservationId = reservationId,
            grantorPartyId = grantorId,
            granteePartyId = granteeId,
            amount = eventMoney,
            settledAt = settledAt,
            occurredAt = occurredAt,
        )

        assertThat(reserved.aggregateType).isEqualTo("DelegationGrant")
        assertThat(reserved.version).isEqualTo(1)
        assertThat(confirmed.aggregateType).isEqualTo("DelegationGrant")
        assertThat(confirmed.eventType).isEqualTo("SpendConfirmed")
        assertThat(confirmed.version).isEqualTo(1)
        assertThat(released.aggregateType).isEqualTo("DelegationGrant")
        assertThat(released.eventType).isEqualTo("SpendReleased")
        assertThat(released.version).isEqualTo(1)
    }
}
