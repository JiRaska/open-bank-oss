// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.entity

import com.openbank.delegation.domain.model.FraudVerdictMode
import com.openbank.delegation.domain.model.ProposalFraudEvidence

/** Flat column form of [ProposalFraudEvidence] (V52), shared by the entity, the UPDATE and the event. */
data class ProposalFraudEvidenceColumns(
    val status: String?,
    val mode: String?,
    val verdict: String?,
    val modelVersion: String?,
    val reasons: String?,
    val unavailableCause: String?,
) {
    companion object {
        private val NONE = ProposalFraudEvidenceColumns(null, null, null, null, null, null)

        fun of(evidence: ProposalFraudEvidence?): ProposalFraudEvidenceColumns = when (evidence) {
            null -> NONE
            is ProposalFraudEvidence.Assessed -> ProposalFraudEvidenceColumns(
                ProposalFraudEvidence.STATUS_ASSESSED,
                evidence.mode.name,
                evidence.verdict,
                evidence.modelVersion,
                evidence.reasons.joinToString(","),
                null,
            )
            is ProposalFraudEvidence.Unavailable -> ProposalFraudEvidenceColumns(
                ProposalFraudEvidence.STATUS_UNAVAILABLE,
                evidence.mode.name,
                null,
                null,
                null,
                evidence.cause.name,
            )
        }

        @Suppress("LongParameterList")
        fun read(
            status: String?,
            mode: String?,
            verdict: String?,
            modelVersion: String?,
            reasons: String?,
            cause: String?,
        ): ProposalFraudEvidence? {
            val m = mode?.let(FraudVerdictMode::valueOf) ?: return null
            return when (status) {
                ProposalFraudEvidence.STATUS_ASSESSED -> ProposalFraudEvidence.Assessed(
                    m,
                    requireNotNull(verdict),
                    requireNotNull(modelVersion),
                    reasons.orEmpty().split(',').filter { it.isNotBlank() },
                )
                ProposalFraudEvidence.STATUS_UNAVAILABLE ->
                    ProposalFraudEvidence.Unavailable(
                        m,
                        ProposalFraudEvidence.UnavailableCause.valueOf(requireNotNull(cause)),
                    )
                else -> null
            }
        }
    }
}
