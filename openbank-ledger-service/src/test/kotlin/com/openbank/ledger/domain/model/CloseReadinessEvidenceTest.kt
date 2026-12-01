// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.domain.model

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

class CloseReadinessEvidenceTest {
    private val month = YearMonth.of(2024, 2)
    private val today = LocalDate.of(2024, 3, 5)
    private val observedAt = Instant.parse("2024-03-01T06:00:00Z")
    private val jobs = mapOf("interest" to setOf("accrual", "capitalization"), "billing" to setOf("billing-cycle"))
    private val principals = mapOf("interest" to "interest-account", "billing" to "billing-account")
    private val bookId = UUID.fromString("00000000-0000-0000-0000-000000000301")

    private fun evidence() = (1..month.lengthOfMonth()).map { day ->
        ClosedDayParticipation(
            businessDate = month.atDay(day),
            observedAt = observedAt,
            mode = "enforce",
            expectedPrincipals = principals,
            reports = principals.map { (name, principal) ->
                ClosedParticipantReport(
                    participant = name,
                    outcome = "RAN",
                    reportedBy = principal,
                    reason = null,
                    exercisedJobs = jobs.getValue(name),
                    sourceRunId = "source-$name-$day",
                    receiptSeq = day.toLong(),
                    reportedAt = observedAt,
                )
            },
            expectedJobs = jobs,
            tieOutRunId = UUID.nameUUIDFromBytes("tie-out-$day".toByteArray()),
            postingsUnchanged = true,
            sourceEvidenceUnchanged = true,
            bookKind = "BANK",
            bookId = bookId,
        )
    }

    private fun evaluate(rows: List<ClosedDayParticipation>) =
        CloseReadiness.evaluate(month, today, principals, rows, jobs)

    @Test
    fun `post-cutoff journal and source changes are independent blocking evidence`() {
        val journalChanged = evidence().toMutableList()
        journalChanged[0] = journalChanged[0].copy(postingsUnchanged = false)
        val sourceChanged = evidence().toMutableList()
        sourceChanged[0] = sourceChanged[0].copy(sourceEvidenceUnchanged = false)

        assertThat(evaluate(journalChanged).days.first().blockers)
            .containsExactly("JOURNALS_CHANGED_AFTER_CLOSE")
        assertThat(evaluate(sourceChanged).days.first().blockers)
            .containsExactly("SOURCE_EVIDENCE_CHANGED_AFTER_CLOSE")
        assertThat(evaluate(journalChanged).eligibleForEnforcement).isFalse()
        assertThat(evaluate(sourceChanged).eligibleForEnforcement).isFalse()
    }

    @Test
    fun `an unexplained skip and an unknown outcome cannot qualify the day`() {
        val skipped = evidence().toMutableList()
        skipped[0] = skipped[0].copy(
            reports = skipped[0].reports.map {
                if (it.participant == "billing") it.copy(outcome = "SKIPPED", reason = " ") else it
            },
        )
        val unknown = evidence().toMutableList()
        unknown[0] = unknown[0].copy(
            reports = unknown[0].reports.map {
                if (it.participant == "billing") it.copy(outcome = "UNKNOWN") else it
            },
        )

        assertThat(evaluate(skipped).days.first().blockers)
            .containsExactly("UNEXPLAINED_SKIP:billing")
        assertThat(evaluate(unknown).days.first().blockers)
            .containsExactly("UNKNOWN_OUTCOME:billing")
        assertThat(evaluate(skipped).eligibleForEnforcement).isFalse()
        assertThat(evaluate(unknown).eligibleForEnforcement).isFalse()
    }

    @Test
    fun `changed or incomplete job requirements invalidate immutable close evidence`() {
        val changed = evidence().toMutableList()
        changed[0] = changed[0].copy(expectedJobs = jobs + ("billing" to setOf("other-job")))
        val incomplete = CloseReadiness.evaluate(
            month = month,
            today = today,
            expectedPrincipals = principals,
            evidence = evidence(),
            requiredJobs = jobs + ("interest" to emptySet()),
        )
        val undeclared = CloseReadiness.evaluate(
            month = month,
            today = today,
            expectedPrincipals = emptyMap(),
            evidence = evidence(),
            requiredJobs = mapOf("interest" to emptySet()),
        )

        assertThat(evaluate(changed).days.first().blockers).containsExactly("JOB_REQUIREMENTS_CHANGED")
        assertThat(incomplete.blockers).contains("JOB_REQUIREMENTS_INCOMPLETE")
        assertThat(undeclared.blockers).contains("NO_DECLARED_PARTICIPANTS", "JOB_REQUIREMENTS_INCOMPLETE")
    }

    @Test
    fun `an explained skip is distinct from an unexplained skip`() {
        val explained = evidence().toMutableList()
        explained[0] = explained[0].copy(
            reports = explained[0].reports.map {
                if (it.participant == "billing") {
                    it.copy(outcome = "SKIPPED", reason = "billing cycle not due", exercisedJobs = emptySet())
                } else {
                    it
                }
            },
        )

        assertThat(evaluate(explained).days.first().blockers).isEmpty()
    }

    @Test
    fun `a missing daily snapshot is not interchangeable with a successful close`() {
        val answer = evaluate(evidence().drop(1))

        assertThat(answer.observedDays).isEqualTo(28)
        assertThat(answer.days.first().blockers).containsExactly("NO_CLOSE_EVIDENCE")
        assertThat(answer.blockers).contains("INCOMPLETE_DAILY_EVIDENCE")
        assertThat(answer.eligibleForEnforcement).isFalse()
    }

    @Test
    fun `readiness and participant snapshots retain their ledger and receipt lineage`() {
        val snapshot = evidence().first()
        val report = snapshot.reports.first()
        val answer = evaluate(evidence())
        val scoped = answer.copy(bookKind = "GENERAL_LEDGER", bookId = bookId)

        assertThat(answer.expectedParticipants).containsExactly("billing", "interest")
        assertThat(answer.month).isEqualTo(month)
        assertThat(answer.observedDays).isEqualTo(29)
        assertThat(answer.requiredDays).isEqualTo(29)
        assertThat(answer.days).hasSize(29)
        assertThat(scoped.bookKind).isEqualTo("GENERAL_LEDGER")
        assertThat(scoped.bookId).isEqualTo(bookId)
        assertThat(snapshot.observedAt).isEqualTo(observedAt)
        assertThat(snapshot.mode).isEqualTo("enforce")
        assertThat(snapshot.expectedPrincipals).isEqualTo(principals)
        assertThat(snapshot.expectedJobs).isEqualTo(jobs)
        assertThat(snapshot.postingsUnchanged).isTrue()
        assertThat(snapshot.sourceEvidenceUnchanged).isTrue()
        assertThat(snapshot.bookKind).isEqualTo("BANK")
        assertThat(snapshot.bookId).isEqualTo(bookId)
        assertThat(report.reason).isNull()
        assertThat(report.sourceRunId).isEqualTo("source-interest-1")
        assertThat(report.receiptSeq).isEqualTo(1)
        assertThat(report.reportedAt).isEqualTo(observedAt)
    }
}
