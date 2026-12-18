// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.model

import com.openbank.libs.approval.SelfApprovalNotAllowedException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/**
 * Lifecycle of one supervisory return revision:
 * DRAFT -> PACKAGED -> APPROVED -> SUBMITTING -> SUBMITTED -> ACKNOWLEDGED | REJECTED.
 *
 * VALIDATION_FAILED records a package attempt the preflight blocked: the failed rules, who and when.
 * It is NOT terminal — the same revision is packaged again once the data is fixed
 * (VALIDATION_FAILED -> PACKAGED or -> VALIDATION_FAILED again). Nothing was frozen and nothing was
 * attested, so there is nothing a new revision would need to protect; the failure stays on the row.
 *
 * PACKAGED freezes the rendered figures ([packageContent]) and hashes them; APPROVED is the
 * four-eyes step — a second person, never the packager, attests that exact content hash. Only an
 * APPROVED return can be claimed for transmission, so nothing unattested ever reaches ČNB.
 *
 * A transport outcome other than [TransportOutcome.SUBMITTED] never moves the return to SUBMITTED:
 * a dry run or a failed transmission releases it to APPROVED, so "nothing was sent" never reads as sent.
 *
 * OUTCOME_UNKNOWN means the transport MAY have delivered (it threw, the request was cancelled
 * mid-call, or the claim's lease expired). It is never resubmitted automatically: only an
 * operator reconcile, after checking with the supervisor, moves it to SUBMITTED or back to APPROVED.
 *
 * SUBMITTING is the claim held while the transport is called: only one caller can move a return
 * APPROVED -> SUBMITTING (a conditional UPDATE), so two concurrent submits never both transmit.
 */
enum class SubmissionState {
    DRAFT,
    VALIDATION_FAILED,
    PACKAGED,
    APPROVED,
    SUBMITTING,
    OUTCOME_UNKNOWN,
    SUBMITTED,
    ACKNOWLEDGED,
    REJECTED,
}

/**
 * What a [com.openbank.finrep.application.port.out.SupervisoryReturnTransport] did with a package.
 * [DRY_RUN] is its own value on purpose — it is never folded into success (CLAUDE.md, the
 * `PushResult.skipped()` lesson): the default adapter transmits nothing and must say so.
 *
 * An adapter returns [FAILED] only when it is CERTAIN nothing reached the supervisor. [UNKNOWN] is
 * recorded by the service, never returned as success, whenever the call may have delivered.
 */
enum class TransportOutcome { SUBMITTED, DRY_RUN, REJECTED, FAILED, UNKNOWN }

/** Identity of a return revision; the idempotency key of the whole lifecycle. */
data class SubmissionKey(val templateId: String, val referencePeriod: LocalDate, val revision: Int) {
    init {
        require(templateId.isNotBlank()) { "templateId must not be blank" }
        require(revision >= 1) { "revision must be >= 1" }
    }
}

/** One call to the transport, recorded whatever its outcome. */
data class SubmissionAttempt(
    val id: UUID,
    val submissionId: UUID,
    val attemptNo: Int,
    val transport: String,
    val outcome: TransportOutcome,
    val transportReference: String?,
    val detail: String?,
    val attemptedBy: String,
    val attemptedAt: Instant,
    /** The claim this attempt was made under; null for attempts not made under a claim. */
    val claimId: UUID? = null,
)

/** The regulator's answer to a SUBMITTED return, recorded by an operator. */
data class SubmissionAcknowledgement(
    val accepted: Boolean,
    val reference: String,
    val message: String?,
    val recordedBy: String,
    val recordedAt: Instant,
)

/** One preflight rule a package attempt failed. */
data class ValidationFailure(val ruleId: String, val message: String)

/** The last blocked package attempt of a revision: the failed rules, who tried and when. */
data class SubmissionValidationFailure(val failures: List<ValidationFailure>, val by: String, val at: Instant)

class SubmissionStateException(message: String) : IllegalStateException(message)

data class SupervisorySubmission(
    val id: UUID,
    val key: SubmissionKey,
    val state: SubmissionState,
    val createdBy: String,
    val createdAt: Instant,
    val reportingFrameworkVersion: String? = null,
    val taxonomyVersion: String? = null,
    val packageHash: String? = null,
    val packagedBy: String? = null,
    val packagedAt: Instant? = null,
    /** The frozen package document (manifest + figures) this revision files; [packageHash] is its SHA-256. */
    val packageContent: String? = null,
    val approvedBy: String? = null,
    val approvedAt: Instant? = null,
    val submittedAt: Instant? = null,
    val transportReference: String? = null,
    val acknowledgement: SubmissionAcknowledgement? = null,
    val claimedAt: Instant? = null,
    /**
     * Fencing token of the claim that last moved this return to SUBMITTING. Every claim-holder
     * transition is conditional on it, so a holder whose lease lapsed can never overwrite the
     * state of a newer claimant. Kept through OUTCOME_UNKNOWN; cleared once released or settled.
     */
    val claimId: UUID? = null,
    /** The most recent blocked package attempt; kept after a later successful package as history. */
    val validationFailure: SubmissionValidationFailure? = null,
) {
    fun packaged(
        frameworkVersion: String,
        taxonomy: String,
        hash: String,
        content: String,
        by: String,
        at: Instant,
    ): SupervisorySubmission {
        // A legacy PACKAGED row (packaged before the content was frozen) may be packaged again:
        // it carries no attestable content, so it can never be approved as it stands.
        requirePackageable("package")
        require(content.isNotBlank()) { "a package must carry its figures" }
        return copy(
            packageContent = content,
            state = SubmissionState.PACKAGED,
            reportingFrameworkVersion = frameworkVersion,
            taxonomyVersion = taxonomy,
            packageHash = hash,
            packagedBy = by,
            packagedAt = at,
        )
    }

    /** A package attempt the preflight blocked; recorded so the register shows it. */
    fun validationFailed(failures: List<ValidationFailure>, by: String, at: Instant): SupervisorySubmission {
        requirePackageable("record a validation failure for")
        require(failures.isNotEmpty()) { "a validation failure must name at least one failed rule" }
        return copy(
            state = SubmissionState.VALIDATION_FAILED,
            validationFailure = SubmissionValidationFailure(failures, by, at),
        )
    }

    /** DRAFT, VALIDATION_FAILED, or a legacy PACKAGED row with no frozen content. */
    val packageable: Boolean
        get() = state == SubmissionState.DRAFT ||
            state == SubmissionState.VALIDATION_FAILED ||
            (state == SubmissionState.PACKAGED && packageContent == null)

    /**
     * Four-eyes approval of the frozen package. The approver must not be the packager — the person
     * who decided which figures to file cannot also be the one who signs them off.
     */
    fun approved(by: String, at: Instant): SupervisorySubmission {
        requireState(SubmissionState.PACKAGED, "approve")
        require(by.isNotBlank()) { "approval requires an actor" }
        if (packageContent == null) {
            throw SubmissionStateException("package was frozen before content attestation existed; package it again")
        }
        if (by == packagedBy) {
            throw SelfApprovalNotAllowedException(by)
        }
        return copy(state = SubmissionState.APPROVED, approvedBy = by, approvedAt = at)
    }

    fun claimed(at: Instant, token: UUID): SupervisorySubmission {
        requireState(SubmissionState.APPROVED, "submit")
        return copy(state = SubmissionState.SUBMITTING, claimedAt = at, claimId = token)
    }

    /** True when a SUBMITTING claim is older than [lease]: its holder is presumed dead. */
    fun claimExpired(now: Instant, lease: java.time.Duration): Boolean =
        state == SubmissionState.SUBMITTING && claimedAt?.plus(lease)?.isBefore(now) ?: true

    /** A claim whose holder died: the transport may have been called, so the outcome is unknown. */
    fun claimLapsed(): SupervisorySubmission {
        requireState(SubmissionState.SUBMITTING, "expire the claim of")
        return copy(state = SubmissionState.OUTCOME_UNKNOWN, claimedAt = null)
    }

    /** Operator resolution of an unknown outcome, after checking with the supervisor. */
    fun reconciled(sent: Boolean, reference: String?, at: Instant): SupervisorySubmission {
        requireState(SubmissionState.OUTCOME_UNKNOWN, "reconcile")
        return if (sent) {
            copy(state = SubmissionState.SUBMITTED, submittedAt = at, transportReference = reference, claimId = null)
        } else {
            copy(state = SubmissionState.APPROVED, claimId = null)
        }
    }

    /** Applies a transport outcome to a claimed return. DRY_RUN and FAILED release it to APPROVED. */
    fun afterTransport(outcome: TransportOutcome, reference: String?, at: Instant): SupervisorySubmission {
        requireState(SubmissionState.SUBMITTING, "record a transport outcome for")
        val released = copy(claimedAt = null, claimId = null)
        return when (outcome) {
            TransportOutcome.SUBMITTED -> released.copy(
                state = SubmissionState.SUBMITTED,
                submittedAt = at,
                transportReference = reference,
            )

            TransportOutcome.REJECTED -> released.copy(state = SubmissionState.REJECTED, transportReference = reference)

            TransportOutcome.DRY_RUN, TransportOutcome.FAILED -> released.copy(state = SubmissionState.APPROVED)

            TransportOutcome.UNKNOWN -> released.copy(state = SubmissionState.OUTCOME_UNKNOWN, claimId = claimId)
        }
    }

    fun acknowledged(ack: SubmissionAcknowledgement): SupervisorySubmission {
        requireState(SubmissionState.SUBMITTED, "record an acknowledgement for")
        return copy(
            state = if (ack.accepted) SubmissionState.ACKNOWLEDGED else SubmissionState.REJECTED,
            acknowledgement = ack,
        )
    }

    private fun requireState(expected: SubmissionState, action: String) {
        if (state != expected) {
            throw SubmissionStateException("cannot $action a submission in state $state (expected $expected)")
        }
    }
}

// Top-level so the lifecycle class stays under detekt's TooManyFunctions threshold.
private fun SupervisorySubmission.requirePackageable(action: String) {
    // A legacy PACKAGED row (packaged before the content was frozen) may be packaged again:
    // it carries no attestable content, so it can never be approved as it stands.
    if (!packageable) {
        throw SubmissionStateException(
            "cannot $action a submission in state $state (expected DRAFT or VALIDATION_FAILED)",
        )
    }
}
