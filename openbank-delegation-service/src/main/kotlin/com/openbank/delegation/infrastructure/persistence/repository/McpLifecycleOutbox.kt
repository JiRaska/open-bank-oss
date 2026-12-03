// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure.persistence.repository

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.delegation.application.usecase.McpJktRefHasher
import com.openbank.delegation.domain.event.McpClientGrantFacts
import com.openbank.delegation.domain.event.McpClientSuspended
import com.openbank.delegation.domain.event.McpClientUnsuspended
import com.openbank.delegation.domain.event.McpOperatorActionRecorded
import com.openbank.delegation.domain.model.DelegationCapability
import com.openbank.delegation.domain.model.DelegationResourceType
import com.openbank.libs.domain.event.DomainEvent
import io.smallrye.mutiny.Uni
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * ADR-0384 D2: writes MCP_CLIENT lifecycle events into `delegation_outbox` INSIDE the caller's
 * transaction, for both transaction styles this module uses (a Vert.x [SqlConnection] for the
 * connect ceremony, a Hibernate Reactive session for revocation). The facts are read back from the
 * grant rows in that same transaction, so an event can never describe a grant the commit did not.
 */
@ApplicationScoped
class McpLifecycleOutbox(private val objectMapper: ObjectMapper, private val jktRefs: McpJktRefHasher) {

    fun facts(connection: SqlConnection, grantIds: List<UUID>): Uni<List<McpClientGrantFacts>> =
        if (grantIds.isEmpty()) {
            Uni.createFrom().item(emptyList())
        } else {
            connection.preparedQuery(FACTS_BY_ID_PG)
                .execute(Tuple.tuple().addArrayOfUUID(grantIds.toTypedArray()))
                .map { rows -> rows.map { it.facts() } }
        }

    fun factsForRequest(connection: SqlConnection, requestRef: String): Uni<List<McpClientGrantFacts>> =
        connection.preparedQuery(FACTS_BY_REQUEST_PG).execute(Tuple.of(requestRef)).map { rows ->
            rows.map { it.facts() }
        }

    fun persist(connection: SqlConnection, events: List<DomainEvent>, synthetic: Boolean): Uni<Void> {
        if (events.isEmpty()) return Uni.createFrom().voidItem()
        val tuples = events.map { event ->
            Tuple.of(
                event.eventId,
                event.aggregateId,
                event.eventType,
                objectMapper.writeValueAsString(event),
                event.occurredAt.atOffset(ZoneOffset.UTC),
                synthetic,
            )
        }
        return connection.preparedQuery(INSERT_PG).executeBatch(tuples).replaceWithVoid()
    }

    @Suppress("UNCHECKED_CAST")
    fun facts(session: Mutiny.Session, grantIds: List<UUID>): Uni<List<McpClientGrantFacts>> = if (grantIds.isEmpty()) {
        Uni.createFrom().item(emptyList())
    } else {
        session.createNativeQuery<Array<Any?>>(FACTS_BY_ID_HIBERNATE)
            .setParameter("ids", grantIds)
            .resultList
            .map { rows -> rows.map { factsOf(it) } }
    }

    fun persist(session: Mutiny.Session, events: List<DomainEvent>): Uni<Void> {
        var chain: Uni<Void> = Uni.createFrom().voidItem()
        events.forEach { event ->
            chain = chain.flatMap {
                session.createNativeQuery<Any>(INSERT_HIBERNATE)
                    .setParameter("eventId", event.eventId)
                    .setParameter("aggregateId", event.aggregateId)
                    .setParameter("eventType", event.eventType)
                    .setParameter("payload", objectMapper.writeValueAsString(event))
                    .setParameter("createdAt", event.occurredAt.atOffset(ZoneOffset.UTC))
                    .setParameter("client", clientOf(event).orEmpty())
                    .executeUpdate()
                    .replaceWithVoid()
            }
        }
        return chain
    }

    /**
     * The client a client-scoped event is about; null for grant-scoped events. Client-scoped events
     * are tainted synthetic only if every selection that client has ever had was synthetic; one real
     * selection makes them real (see INSERT_HIBERNATE).
     */
    private fun clientOf(event: DomainEvent): String? = when (event) {
        is McpClientSuspended -> event.clientId
        is McpClientUnsuspended -> event.clientId
        is McpOperatorActionRecorded -> event.clientId
        else -> null
    }

    private fun Row.facts(): McpClientGrantFacts = McpClientGrantFacts(
        grantId = getUUID("id"),
        connectionId = getUUID("mcp_connection_id"),
        grantorPartyId = getUUID("grantor_party_id"),
        clientId = getString("grantee_client_id"),
        resourceType = DelegationResourceType.valueOf(getString("resource_type")),
        resourceId = getUUID("resource_id"),
        capabilities = capabilities(getString("caps")),
        expiresAt = getOffsetDateTime("valid_to"),
        jktRef = jktRefs.refOf(getString("grantee_key_thumbprint")),
    )

    @Suppress("MagicNumber") // positional columns of FACTS_BY_ID_HIBERNATE, in order
    private fun factsOf(row: Array<Any?>): McpClientGrantFacts = McpClientGrantFacts(
        grantId = row[0] as UUID,
        connectionId = row[1] as? UUID,
        grantorPartyId = row[2] as UUID,
        clientId = row[3] as String,
        resourceType = DelegationResourceType.valueOf(row[4] as String),
        resourceId = row[5] as UUID,
        capabilities = capabilities(row[8] as? String),
        expiresAt = (row[6] as? String)?.let { OffsetDateTime.parse(it) },
        jktRef = jktRefs.refOf(row[7] as? String),
    )

    private fun capabilities(csv: String?): Set<DelegationCapability> = csv.orEmpty().split(',')
        .filter { it.isNotBlank() }
        .mapNotNullTo(linkedSetOf()) { name -> DelegationCapability.entries.firstOrNull { it.name == name } }

    private companion object {
        const val COLUMNS = """
            g.id, g.mcp_connection_id, g.grantor_party_id, g.grantee_client_id, g.resource_type, g.resource_id,
            g.valid_to, g.grantee_key_thumbprint,
            (SELECT string_agg(c.capability, ',' ORDER BY c.capability)
               FROM delegation_capabilities AS c WHERE c.grant_id = g.id) AS caps
        """
        const val FACTS_BY_ID_PG = "SELECT $COLUMNS FROM delegation_grants AS g " +
            "WHERE g.id = ANY($1::uuid[]) AND g.grantee_type = 'MCP_CLIENT' ORDER BY g.id"
        const val FACTS_BY_REQUEST_PG = "SELECT $COLUMNS FROM delegation_grants AS g " +
            "JOIN mcp_connect_selected_accounts AS a ON a.grant_id = g.id " +
            "WHERE a.request_ref = $1 AND g.grantee_type = 'MCP_CLIENT' ORDER BY g.id"

        // Hibernate native queries: timestamps as ISO text, so no driver-specific temporal mapping.
        const val FACTS_BY_ID_HIBERNATE = """
            SELECT g.id, g.mcp_connection_id, g.grantor_party_id, g.grantee_client_id, g.resource_type,
                   g.resource_id,
                   to_char(g.valid_to AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
                   g.grantee_key_thumbprint,
                   (SELECT string_agg(c.capability, ',' ORDER BY c.capability)
                      FROM delegation_capabilities AS c WHERE c.grant_id = g.id)
            FROM delegation_grants AS g
            WHERE g.id IN (:ids) AND g.grantee_type = 'MCP_CLIENT'
            ORDER BY g.id
        """

        // The id comes from Hibernate's pooled `delegation_outbox_seq`, never the BIGSERIAL default:
        // the entity path allocates blocks from that sequence, so a default-generated id collides
        // with an id Hibernate already handed out (duplicate key on delegation_outbox_pkey). Taking
        // nextval reserves a whole block, of which only its upper bound is used here.
        const val INSERT_PG = """
            INSERT INTO delegation_outbox (id, event_id, aggregate_id, event_type, payload, created_at, synthetic)
            VALUES (nextval('delegation_outbox_seq'), $1, $2, $3, $4, $5, $6)
        """
        const val INSERT_HIBERNATE = """
            INSERT INTO delegation_outbox (id, event_id, aggregate_id, event_type, payload, created_at, synthetic)
            VALUES (nextval('delegation_outbox_seq'), :eventId, :aggregateId, :eventType, :payload, :createdAt,
                    -- ADR-0252 taint. A grant-scoped event inherits its grant's selection. A client-scoped
                    -- event (suspension, operator record) is synthetic ONLY if every selection the client
                    -- has ever had was synthetic (bool_and). A client with any real selection is real, so
                    -- a mixed client's stop is never hidden as synthetic from real-traffic consumers.
                    -- A client with no selections at all is real (FALSE).
                    coalesce(
                        (SELECT bool_or(a.synthetic) FROM mcp_connect_selected_accounts AS a
                          WHERE a.grant_id = :aggregateId),
                        (SELECT bool_and(a.synthetic) FROM mcp_connect_selected_accounts AS a
                           JOIN mcp_connect_requests AS r ON r.request_ref = a.request_ref
                          WHERE r.client_id = :client),
                        FALSE))
        """
    }
}
