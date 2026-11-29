// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.domain.model

import com.openbank.libs.close.CloseOutcome
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate

class CloseParticipationEvidenceTest {
    private val businessDate = LocalDate.of(2026, 11, 28)
    private val reportedAt = Instant.parse("2026-11-29T06:00:00Z")
    private val sourceRunId = "a".repeat(64)

    private fun ranRecord(participant: String = "interest", at: Instant = reportedAt, date: LocalDate = businessDate) =
        CloseParticipationRecord(
            businessDate = date,
            participant = participant,
            outcome = ParticipationOutcome.RAN,
            journalsPosted = 3,
            itemsProcessed = 7,
            reason = null,
            reportedBy = "$participant-service",
            reportedAt = at,
            late = false,
            exercisedJobs = setOf("accrual", "capitalization"),
            sourceRunId = sourceRunId,
        )

    @Test
    fun `RAN receipt preserves counts jobs source identity and actor attribution`() {
        val record = ranRecord()

        assertThat(record.businessDate).isEqualTo(businessDate)
        assertThat(record.participant).isEqualTo("interest")
        assertThat(record.outcome).isEqualTo(ParticipationOutcome.RAN)
        assertThat(record.outcome.reported).isEqualTo(CloseOutcome.RAN)
        assertThat(record.outcome.name).isEqualTo("RAN")
        assertThat(record.outcome.requiresReason).isFalse()
        assertThat(record.outcome.toString()).isEqualTo("RAN")
        assertThat(record.journalsPosted).isEqualTo(3)
        assertThat(record.itemsProcessed).isEqualTo(7)
        assertThat(record.reason).isNull()
        assertThat(record.reportedBy).isEqualTo("interest-service")
        assertThat(record.reportedAt).isEqualTo(reportedAt)
        assertThat(record.late).isFalse()
        assertThat(record.exercisedJobs).containsExactlyInAnyOrder("accrual", "capitalization")
        assertThat(record.sourceRunId).isEqualTo(sourceRunId)
    }

    @Test
    fun `participation outcomes preserve shared meaning and operator waiver distinction`() {
        CloseOutcome.entries.forEach { outcome ->
            val participation = ParticipationOutcome.of(outcome)
            assertThat(participation.reported).isEqualTo(outcome)
            assertThat(participation.name).isEqualTo(outcome.name)
            assertThat(ParticipationOutcome.valueOf(outcome.name)).isEqualTo(participation)
        }

        val waived = ParticipationOutcome.WAIVED
        assertThat(waived.reported).isNull()
        assertThat(waived.name).isEqualTo("WAIVED")
        assertThat(waived.requiresReason).isTrue()
        assertThat(waived.toString()).isEqualTo("WAIVED")
        assertThat(waived.hashCode()).isZero()
        assertThat(ParticipationOutcome.RAN.hashCode()).isEqualTo(CloseOutcome.RAN.hashCode())
        assertThat(ParticipationOutcome.valueOf("WAIVED")).isSameAs(waived)
        assertThatThrownBy { ParticipationOutcome.valueOf("UNKNOWN") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `receipt rejects malformed source identity and unbounded job evidence`() {
        assertThatThrownBy { ranRecord().copy(sourceRunId = "not-a-sha-256") }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("SHA-256")
        assertThatThrownBy { ranRecord().copy(sourceRunId = "A".repeat(64)) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("SHA-256")
        assertThatThrownBy { ranRecord().copy(exercisedJobs = setOf("Capitalization")) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("bounded job names")
        assertThatThrownBy { ranRecord().copy(exercisedJobs = setOf("x".repeat(65))) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("bounded job names")

        val atLimit = ranRecord().copy(
            exercisedJobs = (0 until MAX_EXERCISED_JOBS).map { "job-$it" }.toSet(),
        )
        assertThat(atLimit.exercisedJobs).hasSize(MAX_EXERCISED_JOBS)

        val tooManyJobs = (0..MAX_EXERCISED_JOBS).map { "job-$it" }.toSet()
        assertThatThrownBy { ranRecord().copy(exercisedJobs = tooManyJobs) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("at most 16")
    }

    @Test
    fun `receipt fails closed on impossible or unattributed work`() {
        assertThatThrownBy { ranRecord().copy(participant = " ") }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("participant")
        assertThatThrownBy { ranRecord().copy(journalsPosted = -1) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("non-negative")
        assertThatThrownBy { ranRecord().copy(itemsProcessed = -1) }
            .isInstanceOf(LedgerValidationException::class.java)
            .hasMessageContaining("non-negative")
        assertThatThrownBy {
            ranRecord().copy(outcome = ParticipationOutcome.SKIPPED, exercisedJobs = emptySet(), journalsPosted = 0)
        }.isInstanceOf(LedgerValidationException::class.java).hasMessageContaining("requires a reason")
        assertThatThrownBy {
            ranRecord().copy(
                outcome = ParticipationOutcome.SKIPPED,
                reason = "disabled",
                exercisedJobs = setOf("accrual"),
                journalsPosted = 0,
            )
        }.isInstanceOf(LedgerValidationException::class.java).hasMessageContaining("Only RAN")
        assertThatThrownBy {
            ranRecord().copy(
                outcome = ParticipationOutcome.WAIVED,
                reason = "not required",
                exercisedJobs = emptySet(),
            )
        }.isInstanceOf(LedgerValidationException::class.java).hasMessageContaining("cannot have posted journals")
    }

    @Test
    fun `sealing records the locked-day state and refuses clock-skew reordering`() {
        val sealedAt = reportedAt.plusSeconds(60)
        val late = ranRecord().sealedAt(sealedAt, AccountingDayStatus.TIED_OUT, null)
        val locked = ranRecord().sealedAt(sealedAt, AccountingDayStatus.LOCKED, null)
        val current = ranRecord().sealedAt(sealedAt, AccountingDayStatus.OPEN, null)

        assertThat(late.reportedAt).isEqualTo(sealedAt)
        assertThat(late.late).isTrue()
        assertThat(locked.late).isTrue()
        assertThat(current.late).isFalse()
        assertThatThrownBy {
            ranRecord().sealedAt(reportedAt.minusSeconds(1), AccountingDayStatus.OPEN, ranRecord())
        }.isInstanceOf(LedgerConflictException::class.java).hasMessageContaining("must not be ordered before")
    }

    @Test
    fun `completeness uses latest current-day receipt and retains the last real work report`() {
        val later = reportedAt.plusSeconds(60)
        val latest = reportedAt.plusSeconds(120)
        val otherDay = ranRecord(at = latest.plusSeconds(60), date = businessDate.plusDays(1))
        val records = listOf(
            ranRecord(),
            ranRecord().copy(
                outcome = ParticipationOutcome.WAIVED,
                reason = "capitalization not due",
                journalsPosted = 0,
                itemsProcessed = 0,
                exercisedJobs = emptySet(),
                reportedAt = later,
            ),
            ranRecord(participant = "billing", at = latest),
            otherDay,
        )

        val answer = CloseCompleteness.of(
            businessDate = businessDate,
            expected = setOf("interest", "billing"),
            records = records,
        )

        assertThat(answer.businessDate).isEqualTo(businessDate)
        assertThat(answer.expected).containsExactlyInAnyOrder("interest", "billing")
        assertThat(answer.reported.keys).containsExactlyInAnyOrder("interest", "billing")
        assertThat(answer.reported.getValue("interest").outcome).isEqualTo(ParticipationOutcome.WAIVED)
        assertThat(answer.lastWorkReportAt).isEqualTo(latest)
        assertThat(answer.missing).isEmpty()
        assertThat(answer.refused).isEmpty()
        assertThat(answer.pending).isEmpty()
        assertThat(answer.complete).isTrue()
    }

    @Test
    fun `refused and missing participants both hold the day at cutoff`() {
        val refused = ranRecord().copy(
            outcome = ParticipationOutcome.REFUSED,
            reason = "ledger unavailable",
            journalsPosted = 0,
            itemsProcessed = 0,
            exercisedJobs = emptySet(),
        )
        val answer = CloseCompleteness.of(
            businessDate = businessDate,
            expected = setOf("interest", "billing"),
            records = listOf(refused),
        )

        assertThat(answer.missing).containsExactly("billing")
        assertThat(answer.refused).containsExactly("interest")
        assertThat(answer.pending).containsExactlyInAnyOrder("interest", "billing")
        assertThat(answer.complete).isFalse()
        assertThat(answer.lastWorkReportAt).isNull()
        assertThat(CloseParticipantsPendingException(answer.pending).pending).isEqualTo(answer.pending)
    }

    private companion object {
        const val MAX_EXERCISED_JOBS = 16
    }
}
