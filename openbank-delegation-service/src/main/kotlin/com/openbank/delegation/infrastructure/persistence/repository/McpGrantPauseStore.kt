// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.openbank.delegation.application.port.out.McpGrantPausePort
import com.openbank.delegation.application.port.out.PaymentProposalRepository
import com.openbank.delegation.domain.model.McpAnomalyPausePolicy
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Native-SQL pause/resume for MCP_CLIENT grants. The status change bumps `lifecycle_revision`
 * through the V8 trigger. No PARTY lifecycle event is written: the PARTY topic must not carry an
 * MCP grant (ADR-0383 D3). The MCP lifecycle topic (`McpClient*` events) lands with #17995; until
 * then the pause is observable through the grant row, the `openbank_delegation_mcp_anomaly_pause_total`
 * metric and the customer's connection list.
 */
@ApplicationScoped
class McpGrantPauseStore(private val proposals: PaymentProposalRepository) : McpGrantPausePort {

    override suspend fun pause(grantId: UUID, connectionId: UUID?, reason: String): Int = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<UUID>(PAUSE)
                .setParameter("grant", grantId)
                .setParameter("connection", connectionId)
                .setParameter("reason", reason)
                .resultList
                .flatMap { ids ->
                    val now = OffsetDateTime.now(ZoneOffset.UTC)
                    var chain: Uni<Void> = Uni.createFrom().voidItem()
                    ids.forEach { id -> chain = chain.flatMap { proposals.rejectPendingForGrant(id, now) } }
                    chain.replaceWith(ids.size)
                }
        }
    }.awaitSuspending()

    override suspend fun resumeAutoPaused(partyId: UUID, expected: Map<UUID, Long>): Boolean {
        if (expected.isEmpty()) return false
        return Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                var chain: Uni<Int> = Uni.createFrom().item(0)
                expected.forEach { (id, revision) ->
                    chain = chain.flatMap { done ->
                        session.createNativeQuery<Any>(RESUME)
                            .setParameter("id", id)
                            .setParameter("party", partyId)
                            .setParameter("revision", revision)
                            .setParameter("prefix", McpAnomalyPausePolicy.REASON_PREFIX + "%")
                            .executeUpdate()
                            .map { done + it }
                    }
                }
                chain.flatMap { updated ->
                    if (updated == expected.size) {
                        Uni.createFrom().item(true)
                    } else {
                        // Roll the whole resume back: one grant moved since the approval was bound.
                        Uni.createFrom().failure(McpResumeRaceException())
                    }
                }
            }
        }.onFailure(McpResumeRaceException::class.java).recoverWithItem(false).awaitSuspending()
    }

    override suspend fun holdForBank(connectionId: UUID): Int = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Any>(HOLD_FOR_BANK).setParameter("connection", connectionId).executeUpdate()
        }
    }.awaitSuspending()

    override suspend fun hasBankHold(partyId: UUID, connectionId: UUID): Boolean = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Any>(BANK_HOLD)
                .setParameter("party", partyId)
                .setParameter("connection", connectionId)
                .resultList
                .map { it.isNotEmpty() }
        }
    }.awaitSuspending()

    private class McpResumeRaceException : RuntimeException("a paused grant changed during resume")

    private companion object {
        // One connection's grants pause together: a connection is one client on one key, and
        // leaving its read grant live while its propose grant is paused would be a half-stop.
        const val PAUSE = """
            UPDATE delegation_grants
               SET status = 'SUSPENDED', closed_reason = :reason, pause_provenance = 'AUTO_ANOMALY',
                   updated_at = statement_timestamp()
             WHERE grantee_type = 'MCP_CLIENT' AND status = 'ACTIVE'
               AND (id = :grant OR (CAST(:connection AS uuid) IS NOT NULL AND mcp_connection_id = CAST(:connection AS uuid)))
            RETURNING id
        """
        const val RESUME = """
            UPDATE delegation_grants
               SET status = 'ACTIVE', closed_reason = NULL, updated_at = statement_timestamp(),
                   lifecycle_revision = lifecycle_revision + 1
             WHERE id = :id AND grantor_party_id = :party AND grantee_type = 'MCP_CLIENT'
               AND status = 'SUSPENDED' AND lifecycle_revision = :revision AND closed_reason LIKE :prefix
               AND pause_provenance = 'AUTO_ANOMALY'
        """
        const val HOLD_FOR_BANK = """
            UPDATE delegation_grants SET pause_provenance = 'BANK', updated_at = statement_timestamp()
             WHERE mcp_connection_id = :connection AND status = 'SUSPENDED' AND pause_provenance = 'AUTO_ANOMALY'
        """

        // Any hold the customer may not lift: a revoked connection, or a grant of the connection
        // suspended by the bank (BANK provenance, or SUSPENDED without auto-pause provenance). The
        // client-level kill switch (#17995, mcp_client_suspensions) joins here when it lands.
        const val BANK_HOLD = """
            SELECT 1 FROM mcp_connect_requests r
             WHERE r.party_id = :party AND r.connection_id = :connection AND r.revoked_at IS NOT NULL
            UNION ALL
            SELECT 1 FROM delegation_grants g
             WHERE g.grantor_party_id = :party AND g.mcp_connection_id = :connection AND g.status = 'SUSPENDED'
               AND g.pause_provenance IS DISTINCT FROM 'AUTO_ANOMALY'
            LIMIT 1
        """
    }
}
