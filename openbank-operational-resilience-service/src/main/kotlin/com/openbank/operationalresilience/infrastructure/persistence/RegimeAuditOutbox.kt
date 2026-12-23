// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.StaffIdentity
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Writes evidence on the caller's existing transaction; the shared dispatcher owns delivery. */
@ApplicationScoped
class RegimeAuditOutbox(private val mapper: ObjectMapper) {
    suspend fun append(
        connection: SqlConnection,
        aggregateId: UUID,
        eventType: String,
        at: Instant,
        actor: StaffIdentity,
        evidence: Map<String, Any>,
    ) {
        val personId = actor.person ?: throw AccessDenied()
        require(actor.account.isNotBlank())
        val eventId = Ids.newId()
        val payload = mapper.writeValueAsString(
            evidence + mapOf(
                "schemaVersion" to 1,
                "eventId" to eventId,
                "eventType" to eventType,
                "aggregateId" to aggregateId,
                "occurredAt" to at,
                "actor" to actor.account,
                "actorPersonId" to personId,
            ),
        )
        connection.preparedQuery(
            """
            INSERT INTO operational_resilience_outbox
                (id,event_id,aggregate_id,event_type,payload,status,created_at,updated_at)
            VALUES (nextval('operational_resilience_outbox_seq'),$1,$2,$3,$4,'PENDING',$5,$5)
            """.trimIndent(),
        ).execute(Tuple.of(eventId, aggregateId, eventType, payload, at.atOffset(ZoneOffset.UTC))).awaitSuspending()
    }
}
