// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.libs.gdpr.ErasureAction
import com.openbank.libs.gdpr.ErasureItem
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

    /** One statement after another: a Hibernate Reactive session does not run two at a time. */
    fun deleteOwnedRows(): Uni<List<ErasureItem>> = DELETED.fold(Uni.createFrom().item(emptyList())) { done, table ->
        done.chain { items ->
            session.createNativeQuery<Any>("DELETE FROM $table WHERE party_id = ?1").setParameter(1, id)
                .executeUpdate().map { items + ErasureItem(table, ErasureAction.ERASED, it.toLong()) }
        }
    }

    fun retainedRows(): Uni<List<ErasureItem>> =
        RETAINED.fold(Uni.createFrom().item(emptyList())) { done, (table, link) ->
            done.chain { items ->
                count("$table WHERE $link").map { rows ->
                    if (rows == 0L) {
                        items
                    } else {
                        items + ErasureItem(table, ErasureAction.RETAINED_PENDING_DECISION, rows, NO_PERIOD)
                    }
                }
            }
        }

    private fun count(from: String): Uni<Long> =
        session.createNativeQuery("SELECT count(*) FROM $from", java.lang.Long::class.java)
            .setParameter(1, id).singleResult.map { it.toLong() }

    private companion object {
        // Copies and conveniences: the uploaded files (kyc-service holds the reviewed evidence), the saved
        // payees, and the projection of a consent that consent-service owns.
        val DELETED = listOf("party_document_files", "party_payees", "party_marketing_consent")

        /** Kept on purpose, and counted so that it is visible. Deleting them cannot be undone. */
        val RETAINED = listOf(
            "party_documents" to "party_id = ?1",
            "party_aml_profiles" to "party_id = ?1",
            "party_mandates" to "(principal_party_id = ?1 OR agent_party_id = ?1)",
            "party_statutory_representation_rules" to "principal_party_id = ?1",
            "mcp_native_passkey_age_exception_audit" to "party_id = ?1",
        )
        const val NO_PERIOD = "#15755: no retention period is decided for this dataset in party-service"
    }
}
