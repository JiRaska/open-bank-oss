// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.domain.model

import java.time.Instant

/**
 * GDPR Art. 15 (Right of Access) export of all PII held for a data subject (ADR-0118 §6).
 *
 * Aggregates party-service PII (party record, documents, current declaration), KYC PII (kyc-service),
 * and card PII (card-issuance-service). KYC and card data are fetched best-effort; a section that
 * could not be read is null and named in [missingSections].
 */
data class PartyGdprExport(
    val party: Party,
    val documents: List<PartyDocument>,
    val exportedAt: Instant,
    val kyc: KycSection = KycSection(case = null, readable = true),
    val cardData: List<Map<String, Any?>>? = emptyList(),
    /** The current declaration as stored; null when the party never made one. */
    val declaration: PartyAmlProfile? = null,
) {
    val missingSections: List<String>
        get() = listOfNotNull("kyc".takeUnless { kyc.readable }, "cards".takeIf { cardData == null })
}

/** [case] is null when the party has none, or when kyc-service could not say ([readable] false). */
data class KycSection(val case: Map<String, Any?>?, val readable: Boolean)
