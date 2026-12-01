// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.domain.model

import com.openbank.libs.domain.money.Money
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

class DomesticPaymentEvidenceTest {
    private val createdAt = Instant.parse("2026-11-29T08:00:00Z")
    private val clock = Clock.fixed(Instant.parse("2026-11-29T10:00:00Z"), ZoneOffset.UTC)

    @Test
    fun `payment exposes its complete persisted control and accounting evidence`() {
        val dispatchedAt = Instant.parse("2026-11-29T09:30:00Z")
        val score = RecordedFraudScore(verdict = "REVIEW", score = 87, ruleVersion = "rules-2026.11")
        val payment = payment().copy(
            specificSymbol = "1234567890",
            constantSymbol = "0308",
            technicalAccountCode = "TECH-CZK-1",
            statementLabel = "November invoice",
            rejectReason = DomesticRejectReason.FRAUD_SUSPECTED,
            rejectDetail = "manual control detail",
            schemeDispatchedAt = dispatchedAt,
            holdReview = 3,
            holdDecision = HoldDecision.RELEASE,
            admissionFraudScore = score,
        )

        assertThat(payment.debtorName).isEqualTo("Debtor Name")
        assertThat(payment.creditorName).isEqualTo("Creditor Name")
        assertThat(payment.specificSymbol).isEqualTo("1234567890")
        assertThat(payment.constantSymbol).isEqualTo("0308")
        assertThat(payment.technicalAccountCode).isEqualTo("TECH-CZK-1")
        assertThat(payment.statementLabel).isEqualTo("November invoice")
        assertThat(payment.rejectReason).isEqualTo(DomesticRejectReason.FRAUD_SUSPECTED)
        assertThat(payment.rejectDetail).isEqualTo("manual control detail")
        assertThat(payment.schemeDispatchedAt).isEqualTo(dispatchedAt)
        assertThat(payment.holdReview).isEqualTo(3)
        assertThat(payment.holdDecision).isEqualTo(HoldDecision.RELEASE)
        assertThat(payment.admissionFraudScore).isSameAs(score)
        assertThat(score.verdict).isEqualTo("REVIEW")
        assertThat(score.score).isEqualTo(87)
        assertThat(score.ruleVersion).isEqualTo("rules-2026.11")
    }

    @Test
    fun `transition records rejection evidence and clears stale rejection metadata otherwise`() {
        val rejected = payment().transitionTo(
            DomesticPaymentStatus.REJECTED,
            reason = DomesticRejectReason.INSUFFICIENT_FUNDS,
            detail = "available balance is lower than the amount",
            clock = clock,
        )
        assertThat(rejected.rejectReason).isEqualTo(DomesticRejectReason.INSUFFICIENT_FUNDS)
        assertThat(rejected.rejectDetail).isEqualTo("available balance is lower than the amount")

        val validated = payment().copy(
            rejectReason = DomesticRejectReason.TECHNICAL_ERROR,
            rejectDetail = "stale detail",
        ).transitionTo(DomesticPaymentStatus.VALIDATED, clock = clock)
        assertThat(validated.rejectReason).isNull()
        assertThat(validated.rejectDetail).isNull()
    }

    @Test
    fun `aggregate revision rejects zero as well as negative values`() {
        assertThatThrownBy { payment().copy(aggregateRevision = 0) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("aggregateRevision must be positive")
        assertThatThrownBy { payment().copy(aggregateRevision = -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `hold expiry uses the first hold instant and legacy fallback only while held`() {
        val heldAt = Instant.parse("2026-11-29T08:15:00Z")
        val legacyWrite = Instant.parse("2026-11-29T08:45:00Z")
        val held = payment(DomesticPaymentStatus.HELD).copy(heldAt = heldAt, updatedAt = legacyWrite)
        val term = Duration.ofMinutes(45)

        assertThat(held.holdExpiresAt(term)).isEqualTo(Instant.parse("2026-11-29T09:00:00Z"))
        assertThat(held.copy(heldAt = null).holdExpiresAt(term))
            .isEqualTo(Instant.parse("2026-11-29T09:30:00Z"))
        DomesticPaymentStatus.entries.filter { it != DomesticPaymentStatus.HELD }.forEach { status ->
            assertThat(payment(status).holdExpiresAt(term)).describedAs(status.name).isNull()
        }
    }

    @Test
    fun `scoped initiator retains its principal and exact debtor account boundary`() {
        val accountId = UUID.fromString("00000000-0000-0000-0000-000000000201")
        val scoped = InitiatorScope.Scoped(principal = "edge-payment-initiator", debtorAccountId = accountId)

        assertThat(scoped.principal).isEqualTo("edge-payment-initiator")
        assertThat(scoped.debtorAccountId).isEqualTo(accountId)
        assertThat(scoped.permits(accountId)).isTrue()
        assertThat(scoped.permits(UUID.fromString("00000000-0000-0000-0000-000000000202"))).isFalse()
        assertThat(InitiatorScope.Scoped("edge-payment-initiator", null).permits(accountId)).isFalse()
    }

    private fun payment(status: DomesticPaymentStatus = DomesticPaymentStatus.RECEIVED) = DomesticPayment(
        id = UUID.fromString("00000000-0000-0000-0000-000000000101"),
        idempotencyKey = "idem-evidence",
        status = status,
        debtorAccountId = UUID.fromString("00000000-0000-0000-0000-000000000102"),
        debtorAccountNumber = "1234567899",
        debtorBankCode = "0800",
        debtorName = "Debtor Name",
        creditorAccountNumber = "0987654327",
        creditorBankCode = "2010",
        creditorName = "Creditor Name",
        amount = Money.of("20.00", "CZK"),
        variableSymbol = "20261129",
        specificSymbol = null,
        constantSymbol = null,
        messageForPayee = "invoice 42",
        priority = DomesticPaymentPriority.STANDARD,
        transferScope = DomesticTransferScope.INTERNAL_CLIENT,
        technicalAccountCode = null,
        statementLabel = null,
        endToEndId = "DOM-EVIDENCE-1",
        rejectReason = null,
        rejectDetail = null,
        submittedAt = null,
        settledAt = null,
        createdAt = createdAt,
        updatedAt = createdAt,
    )
}
