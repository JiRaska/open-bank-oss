// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.openbank.delegation.application.port.out.McpProposalActivityPort
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Index-backed: the grant count and the recent set ride `idx_payment_proposals_grant_created` and
 * `idx_payment_proposals_party` ranges; the "seen before" probe is a point lookup on
 * `idx_payment_proposals_party_creditor (party_id, creditor_iban, created_at)`; key churn is a range on
 * `idx_delegation_grants_mcp_client_created` (all V59). The recent set is capped at `maxRecent` rows;
 * the history probe is exact. Own-account transfers (no creditor) never count as a payee.
 */
@ApplicationScoped
class McpProposalActivityStore : McpProposalActivityPort {

    override suspend fun countForGrantSince(grantId: UUID, since: OffsetDateTime): Int = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Number>(COUNT_FOR_GRANT)
                .setParameter("grant", grantId)
                .setParameter("since", since)
                .singleResult
                .map { it.toInt() }
        }
    }.awaitSuspending()

    override suspend fun newPayeeProposalsSince(partyId: UUID, since: OffsetDateTime, maxRecent: Int): Int =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Number>(NEW_PAYEES)
                    .setParameter("party", partyId)
                    .setParameter("since", since)
                    .setParameter("max", maxRecent)
                    .singleResult
                    .map { it.toInt() }
            }
        }.awaitSuspending()

    override suspend fun distinctKeysForClientSince(partyId: UUID, clientId: String, since: OffsetDateTime): Int =
        Panache.withSession {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Number>(DISTINCT_KEYS)
                    .setParameter("party", partyId)
                    .setParameter("client", clientId)
                    .setParameter("since", since)
                    .singleResult
                    .map { it.toInt() }
            }
        }.awaitSuspending()

    private companion object {
        const val COUNT_FOR_GRANT = """
            SELECT count(*) FROM delegation_payment_proposals WHERE grant_id = :grant AND created_at >= :since
        """
        const val DISTINCT_KEYS = """
            SELECT count(DISTINCT grantee_key_thumbprint) FROM delegation_grants
             WHERE grantor_party_id = :party AND grantee_type = 'MCP_CLIENT' AND grantee_client_id = :client
               AND created_at >= :since AND grantee_key_thumbprint IS NOT NULL
        """
        const val NEW_PAYEES = """
            WITH recent AS (
                SELECT creditor_iban FROM delegation_payment_proposals
                 WHERE party_id = :party AND created_at >= :since AND creditor_iban IS NOT NULL
                 ORDER BY created_at DESC
                 LIMIT :max
            )
            SELECT count(*) FROM recent r
             WHERE NOT EXISTS (
                   SELECT 1 FROM delegation_payment_proposals o
                    WHERE o.party_id = :party AND o.creditor_iban = r.creditor_iban AND o.created_at < :since
             )
        """
    }
}
