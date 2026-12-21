// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.security

import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.SqlConnection
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.ForbiddenException
import java.util.UUID

/** Reads committed grants on every call; database failures propagate rather than authorize. */
@ApplicationScoped
class EntityGrantLookup(private val pool: PgPool) {
    suspend fun isGranted(personId: String, entityId: String): Boolean {
        if (personId.isBlank() || entityId.isBlank()) return false
        val rows = pool.preparedQuery(
            """
            SELECT EXISTS (
                SELECT 1 FROM resilience_entity_access_grants
                WHERE person_id = $1 AND entity_id = $2
                  AND revoked_at IS NULL
                  AND valid_from <= statement_timestamp()
                  AND expires_at > statement_timestamp()
            ) AS allowed
            """.trimIndent(),
        ).execute(Tuple.of(personId, entityId)).awaitSuspending()
        return rows.first().getBoolean("allowed")
    }

    /** Call inside the mutation transaction. Revocation waits for the shared row lock. */
    suspend fun requireGranted(connection: SqlConnection, personId: String, entityId: String): UUID {
        if (personId.isBlank() || entityId.isBlank()) throw ForbiddenException()
        val rows = connection.preparedQuery(
            """
            SELECT grant_id FROM resilience_entity_access_grants
            WHERE person_id = $1 AND entity_id = $2 AND revoked_at IS NULL
              AND valid_from <= statement_timestamp() AND expires_at > statement_timestamp()
            ORDER BY expires_at DESC, grant_id
            LIMIT 1 FOR SHARE
            """.trimIndent(),
        ).execute(Tuple.of(personId, entityId)).awaitSuspending()
        return rows.firstOrNull()?.getUUID("grant_id") ?: throw ForbiddenException()
    }

    /** Recheck expiry immediately before completing the mutation; call on the same connection. */
    suspend fun requireStillGranted(connection: SqlConnection, grantId: UUID) {
        val rows = connection.preparedQuery(
            """
            SELECT EXISTS (
                SELECT 1 FROM resilience_entity_access_grants
                WHERE grant_id = $1 AND revoked_at IS NULL
                  AND valid_from <= statement_timestamp() AND expires_at > statement_timestamp()
            ) AS allowed
            """.trimIndent(),
        ).execute(Tuple.of(grantId)).awaitSuspending()
        if (!rows.first().getBoolean("allowed")) throw ForbiddenException()
    }
}
