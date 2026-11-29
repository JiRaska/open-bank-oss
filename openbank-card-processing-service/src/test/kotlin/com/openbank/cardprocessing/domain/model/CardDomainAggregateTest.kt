// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.cardprocessing.domain.model

import com.openbank.libs.domain.cards.scheme.CardScheme
import com.openbank.libs.domain.cards.scheme.NetworkTokenStatus
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

class CardDomainAggregateTest {

    @Test
    fun `authorization status separates fund holds and terminal states exactly`() {
        assertThat(AuthorizationStatus.APPROVED.holdsFunds).isTrue()
        assertThat(AuthorizationStatus.PARTIALLY_CLEARED.holdsFunds).isTrue()
        assertThat(AuthorizationStatus.DECLINED.holdsFunds).isFalse()
        assertThat(AuthorizationStatus.CLEARED.holdsFunds).isFalse()
        assertThat(AuthorizationStatus.REVERSED.holdsFunds).isFalse()
        assertThat(AuthorizationStatus.EXPIRED.holdsFunds).isFalse()

        assertThat(AuthorizationStatus.DECLINED.isTerminal).isTrue()
        assertThat(AuthorizationStatus.CLEARED.isTerminal).isTrue()
        assertThat(AuthorizationStatus.REVERSED.isTerminal).isTrue()
        assertThat(AuthorizationStatus.EXPIRED.isTerminal).isTrue()
        assertThat(AuthorizationStatus.APPROVED.isTerminal).isFalse()
        assertThat(AuthorizationStatus.PARTIALLY_CLEARED.isTerminal).isFalse()
    }

    @Test
    fun `authorization preserves merchant attribution and optimistic-lock version`() {
        val authorization = authorization().copy(version = 7)

        assertThat(authorization.mcc).isEqualTo("5411")
        assertThat(authorization.merchantName).isEqualTo("Synthetic Grocery")
        assertThat(authorization.merchantCountry).isEqualTo("CZ")
        assertThat(authorization.version).isEqualTo(7)
        assertThat(authorization().version).isZero()
    }

    @Test
    fun `token mirror preserves wallet attribution expiry and network-absence evidence`() {
        val registration = CardTokenRegistration(
            id = UUID.fromString("00000000-0000-0000-0000-000000000021"),
            cardId = UUID.fromString("00000000-0000-0000-0000-000000000022"),
            tokenReference = "synthetic-token-reference",
            requestorId = "synthetic-wallet",
            requestorLabel = "Synthetic Wallet",
            last4 = "1234",
            status = NetworkTokenStatus.ACTIVE,
            scheme = CardScheme.SIMULATOR,
            expiry = LocalDate.of(2030, 12, 31),
            provisionedAt = Instant.parse("2026-11-01T10:00:00Z"),
            updatedAt = Instant.parse("2026-11-02T10:00:00Z"),
        )

        assertThat(registration.requestorId).isEqualTo("synthetic-wallet")
        assertThat(registration.requestorLabel).isEqualTo("Synthetic Wallet")
        assertThat(registration.last4).isEqualTo("1234")
        assertThat(registration.expiry).isEqualTo(LocalDate.of(2030, 12, 31))
        assertThat(registration.absentAtNetwork).isFalse()
        assertThat(registration.copy(absentAtNetwork = true).absentAtNetwork).isTrue()
    }

    @Test
    fun `dispute and evidence records preserve amounts currencies and operator references`() {
        val dispute = CardDisputeCase(
            id = UUID.fromString("00000000-0000-0000-0000-000000000031"),
            authorizationId = UUID.fromString("00000000-0000-0000-0000-000000000032"),
            cardId = UUID.fromString("00000000-0000-0000-0000-000000000033"),
            networkCaseId = "synthetic-network-case",
            reasonCode = "10.4",
            amountMinorUnits = 12_345,
            currencyCode = "CZK",
            status = DisputeStatus.EVIDENCE_SUBMITTED,
            scheme = CardScheme.SIMULATOR,
            schemeStatus = "EVIDENCE_RECEIVED",
            respondByDate = LocalDate.of(2026, 12, 15),
            evidenceReference = "synthetic-latest-evidence",
            openedAt = Instant.parse("2026-11-01T10:00:00Z"),
            updatedAt = Instant.parse("2026-11-02T10:00:00Z"),
        )
        val evidence = DisputeEvidenceRecord(
            id = UUID.fromString("00000000-0000-0000-0000-000000000034"),
            disputeId = dispute.id,
            documentReference = "synthetic-evidence-document",
            note = "Synthetic operator note",
            schemeStatus = "EVIDENCE_RECEIVED",
            submittedAt = Instant.parse("2026-11-02T10:00:00Z"),
        )

        assertThat(dispute.reasonCode).isEqualTo("10.4")
        assertThat(dispute.amountMinorUnits).isEqualTo(12_345)
        assertThat(dispute.currencyCode).isEqualTo("CZK")
        assertThat(dispute.evidenceReference).isEqualTo("synthetic-latest-evidence")
        assertThat(evidence.note).isEqualTo("Synthetic operator note")
    }

    @Test
    fun `counted spend preserves all three independently measured buckets`() {
        val spend = CountedSpend(
            todayMinorUnits = 1_111,
            thisMonthMinorUnits = 22_222,
            thisMonthInCategoryMinorUnits = 3_333,
        )

        assertThat(spend.todayMinorUnits).isEqualTo(1_111)
        assertThat(spend.thisMonthMinorUnits).isEqualTo(22_222)
        assertThat(spend.thisMonthInCategoryMinorUnits).isEqualTo(3_333)
    }

    @Test
    fun `spend windows use the accounting timezone and exact day and month boundaries`() {
        val clock = Clock.fixed(Instant.parse("2026-07-15T00:30:00Z"), ZoneId.of("Europe/Prague"))

        val window = SpendWindow.resolve(clock)

        assertThat(window.dayStart).isEqualTo(Instant.parse("2026-07-14T22:00:00Z"))
        assertThat(window.monthStart).isEqualTo(Instant.parse("2026-06-30T22:00:00Z"))
        assertThat(window.now).isEqualTo(Instant.parse("2026-07-15T00:30:00Z"))
    }

    private fun authorization() = CardAuthorization(
        id = UUID.fromString("00000000-0000-0000-0000-000000000011"),
        cardId = UUID.fromString("00000000-0000-0000-0000-000000000012"),
        accountId = UUID.fromString("00000000-0000-0000-0000-000000000013"),
        partyId = UUID.fromString("00000000-0000-0000-0000-000000000014"),
        amountMinorUnits = 10_000,
        currencyCode = "CZK",
        channel = PresentmentChannel.CONTACTLESS,
        mcc = "5411",
        merchantName = "Synthetic Grocery",
        merchantCountry = "CZ",
        status = AuthorizationStatus.APPROVED,
        category = "GROCERIES",
        declineReason = null,
        clearedAmountMinorUnits = 0,
        networkReference = "synthetic-acquirer-reference",
        authorizedAt = Instant.parse("2026-11-01T10:00:00Z"),
        expiresAt = Instant.parse("2026-11-08T10:00:00Z"),
        updatedAt = Instant.parse("2026-11-01T10:00:00Z"),
    )
}
