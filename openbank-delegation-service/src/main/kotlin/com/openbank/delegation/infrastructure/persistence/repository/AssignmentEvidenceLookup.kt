// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import java.util.UUID

/** Internal bank reconciliation only. Use the independent retained request, never a customer lookup key. */
internal data class AssignmentEvidenceKey(
    val business: UUID,
    val ceremony: UUID,
    val revision: UUID,
    val actor: UUID,
    val challenge: UUID,
    val document: UUID,
    val originalSha256: String,
    val operationBinding: String,
) {
    override fun toString() = "assignment-evidence-key"
}

/** A recovered document reference records history, it cannot authorize a signature, review or posting. */
internal class AssignmentEvidenceLookup {
    suspend fun find(key: AssignmentEvidenceKey): UUID? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery(ASSIGNMENT_PROOF, UUID::class.java)
                .setParameter("business", key.business)
                .setParameter("ceremony", key.ceremony)
                .setParameter("revision", key.revision)
                .setParameter("actor", key.actor)
                .setParameter("challenge", key.challenge)
                .setParameter("document", key.document)
                .setParameter("original", key.originalSha256)
                .setParameter("binding", key.operationBinding)
                .resultList
        }
    }.awaitSuspending().singleOrNull()
}

// A lost response is recoverable after the last signer leaves ACTIVE_ASSIGNMENT.
// The receipt FK fixes the exact step and document. Expiry or revocation blocks new
// decisions separately. This projection exposes only an immutable bank reference.
internal const val ASSIGNMENT_PROOF = """
    SELECT r.document_receipt_id
      FROM assignment_signature_receipts r
      JOIN assignment_mandates m ON m.ceremony_id = r.ceremony_id
     WHERE r.business_id = :business AND r.ceremony_id = :ceremony AND r.revision = :revision
       AND r.signer_id = :actor AND r.challenge_id = :challenge AND r.document_id = :document
       AND r.original_sha256 = :original AND r.operation_binding = :binding
       AND r.position_no <= m.approved_count AND r.signer_id = m.signers[r.position_no]
"""
