// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.pension.domain.incentive

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant
import java.time.YearMonth
import java.util.UUID

/**
 * The claim lifecycle (ADR-0334 S3): PENDING → SUBMITTED → RECEIVED | REJECTED, and
 * RECEIVED → RETURNED. The agency may pay less than claimed, never more; a terminal claim
 * is never resurrected. The append-only ledger derives its sign from the entry kind.
 */
class IncentiveClaimTest {

    private val now = Instant.parse("2026-11-01T10:00:00Z")
    private val later = now.plusSeconds(60)

    private fun claim(status: ClaimStatus = ClaimStatus.PENDING) = IncentiveClaim(
        id = UUID.randomUUID(), contractId = UUID.randomUUID(), incentiveId = "state-match",
        period = YearMonth.of(2026, 5), basis = BigDecimal("1000"), claimedAmount = BigDecimal("200"),
        currency = "CZK", status = status,
        batchId = if (status == ClaimStatus.PENDING) null else UUID.randomUUID(),
        createdAt = now, updatedAt = now,
    )

    @Test
    fun `a claim is positive and a filed claim belongs to a batch`() {
        assertThatThrownBy { claim().copy(claimedAmount = BigDecimal.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { claim().copy(claimedAmount = BigDecimal("-1")) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { claim(ClaimStatus.SUBMITTED).copy(batchId = null) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("belongs to a batch")
    }

    @Test
    fun `the happy path walks pending to submitted to received to returned`() {
        val batch = UUID.randomUUID()
        val submitted = claim().submit(batch, later)
        assertThat(submitted.status).isEqualTo(ClaimStatus.SUBMITTED)
        assertThat(submitted.batchId).isEqualTo(batch)
        assertThat(submitted.updatedAt).isEqualTo(later)
        val received = submitted.receive(BigDecimal("180"), now.plusSeconds(120))
        assertThat(received.status).isEqualTo(ClaimStatus.RECEIVED)
        assertThat(received.receivedAmount).isEqualByComparingTo("180")
        val returned = received.markReturned(now.plusSeconds(180))
        assertThat(returned.status).isEqualTo(ClaimStatus.RETURNED)
        assertThatThrownBy { returned.markReturned(now) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `only a pending claim can be submitted`() {
        assertThatThrownBy { claim(ClaimStatus.SUBMITTED).submit(UUID.randomUUID(), later) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("only PENDING")
    }

    @Test
    fun `the agency may pay less but never more or zero`() {
        val submitted = claim().submit(UUID.randomUUID(), later)
        assertThat(submitted.receive(BigDecimal("200"), later).receivedAmount).isEqualByComparingTo("200")
        assertThatThrownBy { submitted.receive(BigDecimal("201"), later) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { submitted.receive(BigDecimal.ZERO, later) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { submitted.receive(BigDecimal("-1"), later) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { claim().receive(BigDecimal("100"), later) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `a rejection carries a reason and is terminal`() {
        val rejected = claim().submit(UUID.randomUUID(), later).reject("basis mismatch", later)
        assertThat(rejected.status).isEqualTo(ClaimStatus.REJECTED)
        assertThat(rejected.rejectionReason).isEqualTo("basis mismatch")
        assertThatThrownBy { rejected.submit(UUID.randomUUID(), later) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { rejected.receive(BigDecimal("10"), later) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { rejected.reject("again", later) }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { claim().submit(UUID.randomUUID(), later).reject(" ", later) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { claim().reject("x", later) }
            .isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `the ledger entry sign comes from the kind and the amount is positive`() {
        val received = IncentiveLedgerEntry(
            id = UUID.randomUUID(), contractId = UUID.randomUUID(), incentiveId = "state-match",
            claimId = null, kind = LedgerEntryKind.RECEIVED, amount = BigDecimal("200"),
            taxYear = 2026, period = YearMonth.of(2026, 5), occurredAt = now,
        )
        assertThat(received.signed).isEqualByComparingTo("200")
        assertThat(received.copy(kind = LedgerEntryKind.RETURNED).signed).isEqualByComparingTo("-200")
        assertThatThrownBy { received.copy(amount = BigDecimal.ZERO) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { received.copy(amount = BigDecimal("-5")) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the tax year summary folds the employer exemptions`() {
        val summary = TaxYearSummary(
            contractId = UUID.randomUUID(), taxYear = 2026, currency = "CZK",
            participantContributions = BigDecimal("24000"), employerContributions = BigDecimal("60000"),
            stateIncentives = BigDecimal("3400"), transferIn = BigDecimal.ZERO,
            deductibleAmount = BigDecimal("0"), indicativeTaxSaving = null,
            sharedCapUsedElsewhere = emptyMap(),
            employerExemptions = listOf(
                EmployerExemption(UUID.randomUUID(), BigDecimal("40000"), BigDecimal("40000"), BigDecimal.ZERO),
                EmployerExemption(UUID.randomUUID(), BigDecimal("20000"), BigDecimal("10000"), BigDecimal("10000")),
            ),
        )
        assertThat(summary.employerExempt).isEqualByComparingTo("50000")
        assertThat(summary.employerTaxable).isEqualByComparingTo("10000")
        assertThat(summary.finalizedAt).isNull()
    }
}
