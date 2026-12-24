// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureItem
import com.openbank.libs.gdpr.ErasureStep
import com.openbank.libs.gdpr.PartyErasureSteps
import com.openbank.party.domain.model.ErasureBlocker
import com.openbank.party.domain.model.PartyErasureBlockedException
import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import io.smallrye.mutiny.Uni
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/** Which rows of one party an erasure touches. Every function runs in the caller's transaction. */
internal class PartyErasureRows(private val session: Mutiny.Session, private val id: UUID) {
    fun lockParty(): Uni<PartyEntity?> =
        session.createQuery("from PartyEntity where partyId = ?1", PartyEntity::class.java)
            .setParameter(1, id).setLockMode(LockModeType.PESSIMISTIC_WRITE).singleResultOrNull

    fun refuseWhenHeld(): Uni<Long> =
        count("party_erasure_holds WHERE party_id = ?1 AND released_at IS NULL").invoke { active ->
            if (active > 0) throw PartyErasureBlockedException(listOf(ErasureBlocker.LEGAL_HOLD))
        }

    /** Deletes what is only a copy and counts what is kept. */
    fun erase(): Uni<List<ErasureItem>> = STEPS.on(session, id)

    private fun count(from: String): Uni<Long> =
        session.createNativeQuery("SELECT count(*) FROM $from", java.lang.Long::class.java)
            .setParameter(1, id).singleResult.map { it.toLong() }

    private companion object {
        const val PARTY = "party_id = ?1"
        const val NO_PERIOD = "#15755: no retention period is decided for this dataset in party-service"

        // Deleted: the uploaded files (kyc-service holds the reviewed evidence), the saved payees, and the
        // projection of a consent that consent-service owns. Kept on purpose and counted: deleting the rest
        // cannot be undone.
        val STEPS = PartyErasureSteps(
            ErasureStep.delete("party_document_files", PARTY),
            ErasureStep.delete("party_payees", PARTY),
            ErasureStep.delete("party_marketing_consent", PARTY),
            ErasureStep.pending("party_documents", PARTY, NO_PERIOD),
            ErasureStep.pending("party_aml_profiles", PARTY, NO_PERIOD),
            ErasureStep.pending("party_mandates", "(principal_party_id = ?1 OR agent_party_id = ?1)", NO_PERIOD),
            ErasureStep.pending("party_statutory_representation_rules", "principal_party_id = ?1", NO_PERIOD),
            ErasureStep.pending("mcp_native_passkey_age_exception_audit", PARTY, NO_PERIOD),
        )
    }
}
