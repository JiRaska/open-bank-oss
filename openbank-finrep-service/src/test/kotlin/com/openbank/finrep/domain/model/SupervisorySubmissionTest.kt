// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.model

import com.openbank.libs.approval.SelfApprovalNotAllowedException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

class SupervisorySubmissionTest {
    private val at = Instant.parse("2026-07-01T08:00:00Z")
    private val draft = SupervisorySubmission(
        id = UUID.fromString("00000000-0000-0000-0000-000000000001"),
        key = SubmissionKey("F01.01", LocalDate.parse("2026-06-30"), 1),
        state = SubmissionState.DRAFT,
        createdBy = "op",
        createdAt = at,
    )
    private val packaged = draft.packaged("4.2", "4.2.0.0", "a".repeat(64), "manifest=x\nr1|c1|CZK=1\n", "op", at)
    private val approved = packaged.approved("checker", at)
    private val token = UUID.fromString("00000000-0000-0000-0000-0000000000c1")
    private val claimed = approved.claimed(at, token)

    @Test
    fun `dry run and failure leave the return APPROVED - nothing sent never reads as sent`() {
        assertThat(
            claimed.afterTransport(TransportOutcome.DRY_RUN, null, at).state,
        ).isEqualTo(SubmissionState.APPROVED)
        assertThat(claimed.afterTransport(TransportOutcome.FAILED, null, at).state).isEqualTo(SubmissionState.APPROVED)
        assertThat(claimed.afterTransport(TransportOutcome.DRY_RUN, null, at).submittedAt).isNull()
    }

    @Test
    fun `only a SUBMITTED outcome reaches SUBMITTED, and acknowledgement then settles it`() {
        val submitted = claimed.afterTransport(TransportOutcome.SUBMITTED, "R-1", at)
        assertThat(submitted.state).isEqualTo(SubmissionState.SUBMITTED)
        assertThat(submitted.submittedAt).isEqualTo(at)
        val ack = SubmissionAcknowledgement(true, "ACK-1", null, "op", at)
        assertThat(submitted.acknowledged(ack).state).isEqualTo(SubmissionState.ACKNOWLEDGED)
        assertThat(submitted.acknowledged(ack.copy(accepted = false)).state).isEqualTo(SubmissionState.REJECTED)
        assertThat(
            claimed.afterTransport(TransportOutcome.REJECTED, "R-2", at).state,
        ).isEqualTo(SubmissionState.REJECTED)
    }

    @Test
    fun `the transmission claim is exclusive and a transport outcome needs it`() {
        assertThat(claimed.state).isEqualTo(SubmissionState.SUBMITTING)
        assertThatThrownBy { claimed.claimed(at, token) }.isInstanceOf(SubmissionStateException::class.java)
        assertThatThrownBy { packaged.afterTransport(TransportOutcome.SUBMITTED, null, at) }
            .isInstanceOf(SubmissionStateException::class.java)
    }

    @Test
    fun `an unknown outcome is never resubmittable and only reconcile resolves it`() {
        val unknown = claimed.afterTransport(TransportOutcome.UNKNOWN, null, at)
        assertThat(unknown.state).isEqualTo(SubmissionState.OUTCOME_UNKNOWN)
        assertThat(unknown.claimedAt).isNull()
        assertThatThrownBy { unknown.claimed(at, token) }.isInstanceOf(SubmissionStateException::class.java)
        assertThat(unknown.reconciled(sent = true, reference = "R", at = at).state).isEqualTo(SubmissionState.SUBMITTED)
        assertThat(
            unknown.reconciled(sent = false, reference = null, at = at).state,
        ).isEqualTo(SubmissionState.APPROVED)
    }

    @Test
    fun `a claim lapses only after its lease`() {
        val lease = java.time.Duration.ofMinutes(15)
        assertThat(claimed.claimExpired(at.plusSeconds(60), lease)).isFalse()
        assertThat(claimed.claimExpired(at.plus(lease).plusSeconds(1), lease)).isTrue()
        assertThat(claimed.claimLapsed().state).isEqualTo(SubmissionState.OUTCOME_UNKNOWN)
        assertThat(packaged.claimExpired(at.plus(lease).plusSeconds(1), lease)).isFalse()
    }

    @Test
    fun `illegal transitions are refused`() {
        assertThatThrownBy { draft.afterTransport(TransportOutcome.SUBMITTED, null, at) }
            .isInstanceOf(SubmissionStateException::class.java)
        assertThatThrownBy { packaged.acknowledged(SubmissionAcknowledgement(true, "A", null, "op", at)) }
            .isInstanceOf(SubmissionStateException::class.java)
        assertThatThrownBy { approved.packaged("4.2", "t", "h", "c", "op", at) }
            .isInstanceOf(SubmissionStateException::class.java)
    }

    @Test
    fun `four-eyes - the packager cannot approve, and only an approved package can be claimed`() {
        assertThatThrownBy { packaged.approved("op", at) }.isInstanceOf(SelfApprovalNotAllowedException::class.java)
        assertThatThrownBy { packaged.claimed(at, token) }.isInstanceOf(SubmissionStateException::class.java)
        assertThat(approved.state).isEqualTo(SubmissionState.APPROVED)
        assertThat(approved.approvedBy).isEqualTo("checker")
        assertThatThrownBy { approved.approved("other", at) }.isInstanceOf(SubmissionStateException::class.java)
    }

    @Test
    fun `a legacy package without frozen content cannot be approved, only packaged again`() {
        val legacy = packaged.copy(packageContent = null)
        assertThatThrownBy { legacy.approved("checker", at) }.isInstanceOf(SubmissionStateException::class.java)
        val repackaged = legacy.packaged("4.2", "4.2.0.0", "b".repeat(64), "manifest=y\n", "op2", at)
        assertThat(repackaged.packageContent).isEqualTo("manifest=y\n")
        assertThat(repackaged.packagedBy).isEqualTo("op2")
    }

    @Test
    fun `the timeline interleaves lifecycle steps and attempts in time order`() {
        val attempt = SubmissionAttempt(
            UUID.randomUUID(), draft.id, 1, "dry-run", TransportOutcome.DRY_RUN, null, "nothing sent", "op",
            at.plusSeconds(30),
        )
        val trail = approved.copy(approvedAt = at.plusSeconds(10)).timeline(listOf(attempt))
        assertThat(trail.map { it.kind }).containsExactly("OPENED", "PACKAGED", "APPROVED", "ATTEMPT_DRY_RUN")
        assertThat(trail[2].actor).isEqualTo("checker")
    }

    @Test
    fun `key rejects blank template and non-positive revision`() {
        assertThatThrownBy { SubmissionKey(" ", LocalDate.EPOCH, 1) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            SubmissionKey("F01.01", LocalDate.EPOCH, 0)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `a validation failure is recorded, re-packageable, and kept in the timeline after a later package`() {
        val failures = listOf(ValidationFailure("UNCLASSIFIED_GL_ACCOUNT", "account 999 has no mapping"))
        val failed = draft.validationFailed(failures, "op", at)
        assertThat(failed.state).isEqualTo(SubmissionState.VALIDATION_FAILED)
        assertThat(failed.validationFailure?.failures).isEqualTo(failures)
        assertThatThrownBy { failed.approved("checker", at) }.isInstanceOf(SubmissionStateException::class.java)
        // Failing again is allowed (same revision, data still wrong).
        assertThat(failed.validationFailed(failures, "op2", at).validationFailure?.by).isEqualTo("op2")

        val repackaged = failed.packaged("4.2", "4.2.0.0", "b".repeat(64), "manifest=x\n", "op", at.plusSeconds(60))
        assertThat(repackaged.state).isEqualTo(SubmissionState.PACKAGED)
        assertThat(repackaged.timeline(emptyList()).map { it.kind })
            .containsExactly("OPENED", "VALIDATION_FAILED", "PACKAGED")

        assertThatThrownBy { approved.validationFailed(failures, "op", at) }
            .isInstanceOf(SubmissionStateException::class.java)
        assertThatThrownBy { draft.validationFailed(emptyList(), "op", at) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
