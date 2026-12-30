// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.document.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyDataErasure
import com.openbank.libs.gdpr.PartyErasureSteps
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** Read-only inventory. A completed ceremony alone establishes neither purpose nor a retention deadline. */
@ApplicationScoped
class DocumentPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        // party_ref is text; the cast on the parameter keeps its type a UUID for the driver.
        const val ID = "CAST(CAST(?1 AS uuid) AS text)"
        const val COMPLETED = "EXISTS (SELECT 1 FROM signature_ceremonies c WHERE c.document_id = documents.id " +
            "AND c.status = 'COMPLETED')"
        const val SIGNER = "EXISTS (SELECT 1 FROM jsonb_array_elements(CAST(signers_json AS jsonb)) AS signer(value) " +
            "WHERE lower(jsonb_extract_path_text(signer.value, 'partyRef')) = $ID)"
        const val QUESTION = "#15755: determine the record purpose, applicable retention period and its start"

        val STEPS = PartyErasureSteps(
            ErasureStep.pending(
                "documents",
                "lower(party_ref) = $ID AND $COMPLETED",
                QUESTION,
                dataset = "documents (completed ceremony)",
            ),
            ErasureStep.pending(
                "documents",
                "lower(party_ref) = $ID AND NOT $COMPLETED",
                QUESTION,
                dataset = "documents (other)",
            ),
            ErasureStep.pending("signature_ceremonies", SIGNER, QUESTION),
        )
    }
}
