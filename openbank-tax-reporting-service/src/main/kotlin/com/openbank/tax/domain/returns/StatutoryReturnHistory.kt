// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.domain.returns

import com.openbank.tax.domain.model.requireValid
import java.time.Instant
import java.time.LocalDate

/*
 * The regulatory-reporting officer's view of statutory returns as a HISTORY: what was
 * filed, by whom, in which revision, and what exactly was attested.
 *
 * Nothing here adds state. Every fact is already on the revision row — the actor columns of each
 * lifecycle step and the attested canonical content — so the timeline, the revision chain and the
 * filed artefact are DERIVED, never a second copy that could drift from what was approved.
 */

/** One lifecycle step of a revision, as an officer reads it in an audit trail. */
enum class ReturnEventKind { ASSEMBLED, APPROVED, SUBMITTED, ACKNOWLEDGED, REJECTED }

data class ReturnEvent(val kind: ReturnEventKind, val actor: String, val at: Instant, val detail: String? = null)

/**
 * The revision's audit trail in the order it happened. A step appears only once its actor column
 * is set, so a half-filled row (impossible under the domain's transitions, but cheap to tolerate)
 * never fabricates a step that did not happen.
 */
fun StatutoryReturn.timeline(): List<ReturnEvent> = buildList {
    add(ReturnEvent(ReturnEventKind.ASSEMBLED, assembledBy, assembledAt, "content $contentHash"))
    if (approvedBy != null && approvedAt != null) {
        add(ReturnEvent(ReturnEventKind.APPROVED, approvedBy, approvedAt, attestedHash?.let { "attested $it" }))
    }
    if (submittedBy != null && submittedAt != null) {
        add(ReturnEvent(ReturnEventKind.SUBMITTED, submittedBy, submittedAt, submissionReference))
    }
    if (acknowledgedBy != null && acknowledgedAt != null) {
        val kind = if (status == ReturnStatus.REJECTED) ReturnEventKind.REJECTED else ReturnEventKind.ACKNOWLEDGED
        add(ReturnEvent(kind, acknowledgedBy, acknowledgedAt, acknowledgement))
    }
}

/**
 * The artefact an officer downloads: exactly the canonical content the approver attested, so its
 * SHA-256 equals [StatutoryReturn.contentHash] and anyone can verify the download offline.
 */
fun StatutoryReturn.attestedArtefact(): ByteArray = StatutoryReturn.canonicalContent(
    catalogueId,
    catalogueVersion,
    returnCode,
    entityId,
    period,
    revision,
    datapoints,
    lines,
).toByteArray(Charsets.UTF_8)

/** Filter over the register; every field null means "any". Period bounds are inclusive end dates. */
data class ReturnHistoryFilter(
    val catalogueId: String? = null,
    val returnCode: String? = null,
    val entityId: String? = null,
    val statuses: Set<ReturnStatus> = emptySet(),
    val periodFrom: LocalDate? = null,
    val periodTo: LocalDate? = null,
) {
    init {
        requireValid(periodFrom == null || periodTo == null || !periodFrom.isAfter(periodTo)) {
            "periodFrom $periodFrom is after periodTo $periodTo"
        }
    }
}

/**
 * Keyset position in the register, newest assembly first. Keyset rather than offset: the register
 * grows by a CEÚ revision every working day, and an offset page shifts under a reader while a new
 * revision lands, silently skipping or repeating a row in an audit export.
 */
data class ReturnHistoryCursor(val assembledAt: Instant, val id: java.util.UUID)
