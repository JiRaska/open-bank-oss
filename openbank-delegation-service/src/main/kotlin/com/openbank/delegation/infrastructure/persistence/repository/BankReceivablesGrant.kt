// SPDX-License-Identifier: Apache-2.0
package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.usecase.AssignmentStep
import com.openbank.delegation.application.usecase.LiveReceivablesGrant
import com.openbank.delegation.application.usecase.RetainedAssignmentAuthority
import com.openbank.delegation.domain.model.StatutoryDelegationRule
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import java.time.Instant
import java.util.UUID

/** Read only. The bank issuer and the verified document receipt consumer own the writes. */
internal class BankReceivablesGrant(private val mapper: ObjectMapper) : LiveReceivablesGrant {
    override suspend fun retainedFor(business: UUID, ceremony: UUID): RetainedAssignmentAuthority? {
        val payload = Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery(ACTIVE_ASSIGNMENT, String::class.java)
                    .setParameter("business", business)
                    .setParameter("ceremony", ceremony)
                    .resultList
            }
        }.awaitSuspending().singleOrNull() ?: return null
        return decodeGrant(mapper, payload, business, ceremony)
    }
}

internal fun decodeGrant(
    mapper: ObjectMapper,
    payload: String,
    business: UUID,
    ceremony: UUID,
): RetainedAssignmentAuthority? {
    val row = mapper.readTree(payload)
    if (row.path("business").textValue() != business.toString() ||
        row.path("ceremony").textValue() != ceremony.toString()
    ) {
        return null
    }
    val rule = mapper.treeToValue(row.required("policy"), StatutoryDelegationRule::class.java)
    if (rule.principalPartyId != business) return null
    fun ids(field: String): List<UUID> {
        val values = row.required(field)
        require(values.isArray) { "Invalid assignment roster" }
        return values.map { UUID.fromString(it.textValue()) }
    }
    return RetainedAssignmentAuthority(
        business,
        ceremony,
        row.required("binding").textValue(),
        UUID.fromString(row.required("revision").textValue()),
        rule,
        ids("signers"),
        ids("approved"),
        Instant.parse(row.required("validUntil").textValue()),
        AssignmentStep(
            UUID.fromString(row.required("document").textValue()),
            row.required("original").textValue(),
            row.required("agreement").textValue(),
            UUID.fromString(row.required("challenge").textValue()),
        ),
    )
}

internal const val ACTIVE_ASSIGNMENT = """
    SELECT CAST(jsonb_build_object(
               'business', m.business_id, 'ceremony', m.ceremony_id, 'binding', step.operation_binding,
               'revision', m.revision, 'policy', m.rule_snapshot, 'signers', m.signers,
               'document', m.document_id, 'original', m.original_sha256,
               'agreement', m.agreement_binding, 'challenge', step.challenge_id,
               'validUntil', m.valid_until, 'approved', a.approved
           ) AS text)
    FROM assignment_mandates m
    JOIN assignment_signature_steps step ON step.ceremony_id = m.ceremony_id
      AND step.position_no = m.approved_count + 1 AND step.signer_id = m.signers[step.position_no]
      AND step.reserved_at <= statement_timestamp()
    CROSS JOIN LATERAL (
        SELECT count(*) AS total,
               COALESCE(jsonb_agg(r.signer_id ORDER BY r.position_no), CAST('[]' AS jsonb)) AS approved,
               bool_and(r.signer_id = m.signers[r.position_no] AND r.position_no <= m.approved_count) AS consistent
          FROM assignment_signature_receipts r WHERE r.ceremony_id = m.ceremony_id
    ) a
    WHERE m.business_id = :business AND m.ceremony_id = :ceremony
      AND m.revoked_at IS NULL AND m.valid_from <= statement_timestamp() AND statement_timestamp() < m.valid_until
      AND a.total = m.approved_count AND (a.total = 0 OR a.consistent)
      AND m.approved_count < cardinality(m.signers)
"""
