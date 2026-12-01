// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.domain.event

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class LedgerEventEvidenceTest {
    private val occurredAt = Instant.parse("2026-11-29T08:00:00Z")
    private val aggregateId = UUID.fromString("00000000-0000-0000-0000-000000000201")
    private val transactionId = UUID.fromString("00000000-0000-0000-0000-000000000202")
    private val journalId = UUID.fromString("00000000-0000-0000-0000-000000000203")

    @Test
    fun `journal posted event preserves version and complete posting lineage`() {
        val event = JournalPostedEvent(
            aggregateId = aggregateId,
            version = 17,
            entryNumber = 1042,
            transactionId = transactionId,
            entryDate = LocalDate.of(2026, 11, 28),
            lineCount = 4,
            occurredAt = occurredAt,
            sourceService = "ledger-service",
        )

        assertThat(event.aggregateId).isEqualTo(aggregateId)
        assertThat(event.aggregateType).isEqualTo("JournalEntry")
        assertThat(event.eventType).isEqualTo("JournalPosted")
        assertThat(event.version).isEqualTo(17)
        assertThat(event.entryNumber).isEqualTo(1042)
        assertThat(event.transactionId).isEqualTo(transactionId)
        assertThat(event.entryDate).isEqualTo(LocalDate.of(2026, 11, 28))
        assertThat(event.lineCount).isEqualTo(4)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
        assertThat(event.sourceService).isEqualTo("ledger-service")
    }

    @Test
    fun `journal reversed event preserves optimistic version and both journal references`() {
        val event = JournalReversedEvent(
            aggregateId = aggregateId,
            version = 18,
            originalJournalId = journalId,
            transactionId = transactionId,
            reason = "Erroneous duplicate posting",
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(aggregateId)
        assertThat(event.aggregateType).isEqualTo("JournalEntry")
        assertThat(event.eventType).isEqualTo("JournalReversed")
        assertThat(event.version).isEqualTo(18)
        assertThat(event.originalJournalId).isEqualTo(journalId)
        assertThat(event.transactionId).isEqualTo(transactionId)
        assertThat(event.reason).isEqualTo("Erroneous duplicate posting")
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `account booked change preserves signed delta and posting lineage`() {
        val event = AccountBookedChangedEvent(
            aggregateId = aggregateId,
            version = 23,
            currency = "EUR",
            delta = BigDecimal("-125.50"),
            journalEntryId = journalId,
            transactionId = transactionId,
            entryDate = LocalDate.of(2026, 11, 28),
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(aggregateId)
        assertThat(event.aggregateType).isEqualTo("Account")
        assertThat(event.eventType).isEqualTo("AccountBookedChanged")
        assertThat(event.version).isEqualTo(23)
        assertThat(event.currency).isEqualTo("EUR")
        assertThat(event.delta).isEqualByComparingTo("-125.50")
        assertThat(event.journalEntryId).isEqualTo(journalId)
        assertThat(event.transactionId).isEqualTo(transactionId)
        assertThat(event.entryDate).isEqualTo(LocalDate.of(2026, 11, 28))
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }

    @Test
    fun `FX revaluation event preserves every signed currency movement`() {
        val movements = linkedMapOf(
            "EUR" to BigDecimal("12.34"),
            "USD" to BigDecimal("-56.78"),
        )
        val event = FxRevaluedEvent(
            aggregateId = aggregateId,
            date = LocalDate.of(2026, 11, 28),
            movements = movements,
            occurredAt = occurredAt,
        )

        assertThat(event.aggregateId).isEqualTo(aggregateId)
        assertThat(event.aggregateType).isEqualTo("FxRevaluation")
        assertThat(event.eventType).isEqualTo("FxRevalued")
        assertThat(event.version).isZero()
        assertThat(event.date).isEqualTo(LocalDate.of(2026, 11, 28))
        assertThat(event.movements).containsExactlyEntriesOf(movements)
        assertThat(event.occurredAt).isEqualTo(occurredAt)
    }
}
