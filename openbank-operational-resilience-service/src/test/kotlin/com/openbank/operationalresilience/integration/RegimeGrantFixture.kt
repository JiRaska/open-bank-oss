// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.integration

import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import java.util.UUID

internal suspend fun seedEntityGrant(pool: PgPool, personId: String, entityId: String) {
    pool.preparedQuery(
        """
        INSERT INTO resilience_entity_access_grants
            (grant_id,person_id,entity_id,approved_by,requested_by,approved_at,valid_from,expires_at,approval_ref)
        VALUES ($1,$2,$3,'synthetic-checker','synthetic-maker',now(),
                now()-interval '1 minute',now()+interval '1 day','synthetic')
        """.trimIndent(),
    ).execute(Tuple.of(UUID.randomUUID(), personId, entityId)).awaitSuspending()
}
