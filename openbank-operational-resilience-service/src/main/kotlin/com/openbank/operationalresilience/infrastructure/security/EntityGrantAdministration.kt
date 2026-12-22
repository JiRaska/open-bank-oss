// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.security

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.error.AccessDenied
import com.openbank.libs.domain.error.ValidationFailure
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.governance.StaffIdentity
import com.openbank.operationalresilience.domain.ResilienceEvent
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Internal transaction port. Callers must authenticate and authorize administrators before invocation. */
@ApplicationScoped
class EntityGrantAdministration(private val pool: PgPool, private val mapper: ObjectMapper, private val clock: Clock) {
    suspend fun propose(
        actor: StaffIdentity,
        subjectPersonId: String,
        entityId: String,
        validFrom: Instant,
        expiresAt: Instant,
        reason: String,
    ): UUID {
        val requester = actor.person?.takeIf { actor.strongAuth } ?: throw AccessDenied()
        val requiredFields = listOf(subjectPersonId, entityId, reason)
        if (requiredFields.any { it.isBlank() } || expiresAt <= validFrom) {
            throw ValidationFailure("Invalid grant proposal")
        }
        val id = Ids.newId()
        pool.withTransaction { connection ->
            connection.preparedQuery(
                """
                INSERT INTO resilience_entity_access_proposals
                    (id, person_id, entity_id, requested_by, requested_at, valid_from, expires_at, reason)
                VALUES ($1, $2, $3, $4, now(), $5, $6, $7)
                """.trimIndent(),
            ).execute(
                Tuple.tuple().addValue(id).addValue(subjectPersonId).addValue(entityId).addValue(requester)
                    .addValue(validFrom.atOffset(ZoneOffset.UTC)).addValue(expiresAt.atOffset(ZoneOffset.UTC))
                    .addValue(reason),
            ).flatMap { appendAudit(connection, id, "entity-grant.proposed", actor.account, requester) }
        }.awaitSuspending()
        return id
    }

    suspend fun approve(actor: StaffIdentity, proposalId: UUID) {
        val approver = actor.person ?: throw AccessDenied()
        if (!actor.strongAuth) throw AccessDenied()
        pool.withTransaction { connection ->
            connection.preparedQuery(
                """
                UPDATE resilience_entity_access_proposals SET state = 'APPROVED', decided_by = $2, decided_at = now()
                WHERE id = $1 AND state = 'PENDING' AND requested_by <> $2 AND person_id <> $2
                  AND expires_at > statement_timestamp()
                RETURNING person_id, entity_id, requested_by, valid_from, expires_at
                """.trimIndent(),
            ).execute(Tuple.of(proposalId, approver)).flatMap { rows ->
                val row = rows.firstOrNull() ?: return@flatMap Uni.createFrom().failure(AccessDenied())
                connection.preparedQuery(
                    """
                    INSERT INTO resilience_entity_access_grants
                        (grant_id, person_id, entity_id, requested_by, approved_by, approved_at,
                         valid_from, expires_at, approval_ref)
                    VALUES ($1, $2, $3, $4, $5, now(), $6, $7, $8)
                    """.trimIndent(),
                ).execute(
                    Tuple.tuple().addValue(proposalId).addValue(row.getString("person_id"))
                        .addValue(row.getString("entity_id")).addValue(row.getString("requested_by"))
                        .addValue(approver).addValue(row.getOffsetDateTime("valid_from"))
                        .addValue(row.getOffsetDateTime("expires_at")).addValue(proposalId.toString()),
                ).flatMap { appendAudit(connection, proposalId, "entity-grant.approved", actor.account, approver) }
            }
        }.awaitSuspending()
    }

    suspend fun revoke(actor: StaffIdentity, grantId: UUID) {
        val revoker = actor.person ?: throw AccessDenied()
        if (!actor.strongAuth) throw AccessDenied()
        pool.withTransaction { connection ->
            connection.preparedQuery(
                """
                UPDATE resilience_entity_access_grants SET revoked_at = now(), revoked_by = $2
                WHERE grant_id = $1 AND revoked_at IS NULL
                """.trimIndent(),
            ).execute(Tuple.of(grantId, revoker)).flatMap { rows ->
                if (rows.rowCount() != 1) return@flatMap Uni.createFrom().failure(AccessDenied())
                appendAudit(connection, grantId, "entity-grant.revoked", actor.account, revoker)
            }
        }.awaitSuspending()
    }

    private fun appendAudit(
        connection: SqlConnection,
        aggregateId: UUID,
        type: String,
        actor: String,
        personId: String,
    ): Uni<Int> {
        val eventId = Ids.newId()
        val payload = mapper.copy()
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .writeValueAsString(
                ResilienceEvent(
                    schemaVersion = 1,
                    eventId = eventId,
                    eventType = type,
                    aggregateId = aggregateId,
                    occurredAt = clock.instant().toString(),
                    actor = actor,
                    actorPersonId = personId,
                    grantId = aggregateId,
                ),
            )
        return connection.preparedQuery(
            """
            INSERT INTO operational_resilience_outbox
                (id, event_id, aggregate_id, event_type, payload, status, created_at, updated_at)
            VALUES (nextval('operational_resilience_outbox_seq'), $1, $2, $3, $4, 'PENDING', now(), now())
            """.trimIndent(),
        ).execute(Tuple.of(eventId, aggregateId, type, payload)).map { it.rowCount() }
    }
}
