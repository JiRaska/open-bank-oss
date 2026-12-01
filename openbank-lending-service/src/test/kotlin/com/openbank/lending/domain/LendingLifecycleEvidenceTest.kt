// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.domain

import com.openbank.lending.domain.model.DeclineReview
import com.openbank.lending.domain.model.DeclineReviewDecision
import com.openbank.lending.domain.model.DeclineReviewDecisionRequest
import com.openbank.lending.domain.model.DeclineReviewStatus
import com.openbank.lending.domain.model.ForbearanceAssessment
import com.openbank.lending.domain.model.LoanStatus
import com.openbank.lending.domain.model.LoanTerminationPolicy
import com.openbank.lending.domain.model.WithdrawApplicationRequest
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.OffsetDateTime
import java.util.UUID

class LendingLifecycleEvidenceTest {
    @Test
    fun `only closed written-off and unwound loans are terminal`() {
        val terminal = setOf(LoanStatus.CLOSED, LoanStatus.WRITTEN_OFF, LoanStatus.UNWOUND)

        LoanStatus.entries.forEach { status ->
            assertThat(LoanTerminationPolicy.isTerminal(status))
                .withFailMessage("unexpected terminal classification for %s", status)
                .isEqualTo(status in terminal)
        }
        assertThatThrownBy { LoanTerminationPolicy.requireAllowed(LoanStatus.CLOSED, LoanStatus.ACTIVE) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("terminal")
    }

    @Test
    fun `forbearance rationale accepts its exact minimum and rejects one character less`() {
        val atMinimum = ForbearanceAssessment(
            optionsEvaluated = "term extension; installment deferral",
            outcome = "TERM_EXTENSION",
            rationale = "r".repeat(ForbearanceAssessment.MIN_RATIONALE_LENGTH),
        )

        assertThat(atMinimum.optionsEvaluated).isEqualTo("term extension; installment deferral")
        assertThat(atMinimum.outcome).isEqualTo("TERM_EXTENSION")
        assertThat(atMinimum.rationale).hasSize(10)
        assertThatThrownBy {
            atMinimum.copy(rationale = "r".repeat(ForbearanceAssessment.MIN_RATIONALE_LENGTH - 1))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `decline review retains reviewer evidence and exact decision limits`() {
        val review = DeclineReview(
            id = UUID.fromString("00000000-0000-0000-0000-000000001101"),
            applicationId = UUID.fromString("00000000-0000-0000-0000-000000001102"),
            partyId = UUID.fromString("00000000-0000-0000-0000-000000001103"),
            requestedAt = OffsetDateTime.parse("2026-11-28T10:00:00Z"),
            engineOutcome = "DECLINE",
            engineReasons = "AFFORDABILITY_FAILED:dsti-rule",
            policyVersions = "AFFORDABILITY=3",
            engineDecidedAt = OffsetDateTime.parse("2026-11-27T09:00:00Z"),
            status = DeclineReviewStatus.OVERTURNED,
            reviewedBy = "officer-19",
            reviewedAt = OffsetDateTime.parse("2026-11-29T11:00:00Z"),
            reviewReason = "verified income evidence was missing from the engine input",
            successorApplicationId = UUID.fromString("00000000-0000-0000-0000-000000001104"),
        )
        val minimum = DeclineReviewDecisionRequest(DeclineReviewDecision.OVERTURNED, "r".repeat(10))
        val maximum = DeclineReviewDecisionRequest(DeclineReviewDecision.CONFIRMED, "r".repeat(512))

        assertThat(review.reviewedBy).isEqualTo("officer-19")
        assertThat(review.reviewReason).isEqualTo("verified income evidence was missing from the engine input")
        assertThat(review.status).isEqualTo(DeclineReviewStatus.OVERTURNED)
        assertThat(minimum.outcome.toStatus()).isEqualTo(DeclineReviewStatus.OVERTURNED)
        assertThat(maximum.outcome.toStatus()).isEqualTo(DeclineReviewStatus.CONFIRMED)
        assertThat(minimum.reason).hasSize(10)
        assertThat(maximum.reason).hasSize(512)
        assertThatThrownBy { minimum.copy(reason = "r".repeat(9)) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { minimum.copy(reason = "          ") }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { maximum.copy(reason = "r".repeat(513)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `withdrawal reason accepts its exact minimum and rejects one character less`() {
        val minimum = WithdrawApplicationRequest(
            "r".repeat(WithdrawApplicationRequest.MIN_REASON_LENGTH),
        )

        assertThat(minimum.reason).hasSize(WithdrawApplicationRequest.MIN_REASON_LENGTH)
        assertThatThrownBy {
            minimum.copy(reason = "r".repeat(WithdrawApplicationRequest.MIN_REASON_LENGTH - 1))
        }.isInstanceOf(IllegalArgumentException::class.java)
    }
}
