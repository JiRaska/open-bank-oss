// SPDX-License-Identifier: Apache-2.0
package com.openbank.operationalresilience.infrastructure.persistence

import com.openbank.operationalresilience.infrastructure.security.EntityGrantLookup
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.mutiny.coroutines.uni
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.SqlConnection
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi

/** Revocation serializes with the write; expiration is checked again immediately before commit. */
@ApplicationScoped
class RegimeGrantedTransaction(private val pool: PgPool, private val grants: EntityGrantLookup) {
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun <T> execute(personId: String, entityId: String, action: suspend (SqlConnection) -> T): T =
        pool.withTransaction { conn ->
            uni<T>(CoroutineScope(Dispatchers.Unconfined)) {
                val grantId = grants.requireGranted(conn, personId, entityId)
                val result = action(conn)
                grants.requireStillGranted(conn, grantId)
                result
            }
        }.awaitSuspending()
}
