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

/** Nothing is deleted yet: a signed contract is kept by decision, and nobody has decided about the rest. */
@ApplicationScoped
class DocumentPartyDataErasure : PartyDataErasure {

    override suspend fun erase(partyId: UUID): List<ErasureItem> = STEPS.erase(partyId)

    private companion object {
        // party_ref is text; the cast on the parameter keeps its type a UUID for the driver.
        const val ID = "CAST(CAST(?1 AS uuid) AS text)"
        const val SIGNED = "EXISTS (SELECT 1 FROM signature_ceremonies c WHERE c.document_id = documents.id " +
            "AND c.status = 'COMPLETED')"
        const val CONTRACT = "ADR-0162 and governance.yaml: signed contracts are kept 10 years"
        const val OTHER = "#15755: which unsigned documents may be deleted, and from which date do 10 years run?"

        val STEPS = PartyErasureSteps(
            ErasureStep.retain("documents", "party_ref = $ID AND $SIGNED", CONTRACT, dataset = "documents (signed)"),
            ErasureStep.pending("documents", "party_ref = $ID AND NOT $SIGNED", OTHER, dataset = "documents (other)"),
            ErasureStep.pending("signature_ceremonies", "position($ID in signers_json) > 0", OTHER),
        )
    }
}
