// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.domain.model

import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Register filter for the reporting officer; null / empty means "any". Period bounds are inclusive. */
data class SubmissionHistoryFilter(
    val templateId: String? = null,
    val states: Set<SubmissionState> = emptySet(),
    val periodFrom: LocalDate? = null,
    val periodTo: LocalDate? = null,
) {
    init {
        require(periodFrom == null || periodTo == null || !periodFrom.isAfter(periodTo)) {
            "periodFrom $periodFrom is after periodTo $periodTo"
        }
    }
}

/** Keyset position, newest-created first — stable while new revisions land during a read. */
data class SubmissionHistoryCursor(val createdAt: Instant, val id: UUID)

/** One lifecycle step of a submission, as an officer reads it in an audit trail. */
data class SubmissionEvent(val kind: String, val actor: String?, val at: Instant, val detail: String? = null)

/**
 * The audit trail: lifecycle steps from the submission row, interleaved with every transport
 * attempt (dry runs, failures and reconciles included), in time order.
 */
fun SupervisorySubmission.timeline(attempts: List<SubmissionAttempt>): List<SubmissionEvent> = buildList {
    add(SubmissionEvent("OPENED", createdBy, createdAt, "revision ${key.revision}"))
    validationFailure?.let { f ->
        add(
            SubmissionEvent(
                "VALIDATION_FAILED",
                f.by,
                f.at,
                f.failures.joinToString("; ") { "${it.ruleId}: ${it.message}" },
            ),
        )
    }
    if (packagedAt != null) add(SubmissionEvent("PACKAGED", packagedBy, packagedAt, packageHash?.let { "hash $it" }))
    if (approvedAt !=
        null
    ) {
        add(SubmissionEvent("APPROVED", approvedBy, approvedAt, packageHash?.let { "attested $it" }))
    }
    attempts.forEach {
        add(
            SubmissionEvent(
                "ATTEMPT_${it.outcome}",
                it.attemptedBy,
                it.attemptedAt,
                listOfNotNull(it.transport, it.transportReference, it.detail).joinToString(" · "),
            ),
        )
    }
}.sortedBy { it.at }
