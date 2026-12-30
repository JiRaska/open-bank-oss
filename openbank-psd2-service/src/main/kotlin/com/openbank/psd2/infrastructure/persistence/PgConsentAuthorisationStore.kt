// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.persistence

import com.openbank.libs.domain.identifiers.Ids
import com.openbank.psd2.application.port.out.ApprovalRequest
import com.openbank.psd2.application.port.out.ConsentAuthorisationStore
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

/** [ConsentAuthorisationStore] on PostgreSQL. The window is measured on the DATABASE clock, as for AIS. */
@ApplicationScoped
class PgConsentAuthorisationStore(private val pool: PgPool) : ConsentAuthorisationStore {

    override suspend fun reserve(request: ApprovalRequest): UUID? {
        val id = Ids.newId()
        val row = Tuple.tuple()
            .addUUID(id)
            .addString(request.tppId)
            .addString(request.partyId)
            .addUUID(request.consentId?.let(UUID::fromString))
            .addInteger(PER_PSU)
            .addInteger(PER_CONSENT)
        val inserted = pool.withTransaction { connection ->
            // Two statements, so the count sees every row written before the lock was granted. A consent
            // has one TPP and one party, so this lock covers its own count as well.
            connection.preparedQuery(LOCK).execute(Tuple.of("consent|${request.tppId}|${request.partyId}"))
                .chain { _ -> connection.preparedQuery(RESERVE).execute(row) }
                .map { it.rowCount() }
        }.awaitSuspending()
        return id.takeIf { inserted == 1 }
    }

    override suspend fun attach(reservation: UUID, consentId: String, challengeId: UUID) {
        pool.preparedQuery("UPDATE consent_authorisation SET consent_id = $2, challenge_id = $3 WHERE id = $1")
            .execute(Tuple.of(reservation, UUID.fromString(consentId), challengeId)).awaitSuspending()
    }

    override suspend fun release(reservation: UUID) {
        pool.preparedQuery("DELETE FROM consent_authorisation WHERE id = $1")
            .execute(Tuple.of(reservation)).awaitSuspending()
    }

    override suspend fun of(consentId: String): List<UUID> = pool.preparedQuery(CHALLENGES)
        .execute(Tuple.of(UUID.fromString(consentId))).awaitSuspending().map { it.getUUID("challenge_id") }

    private companion object {
        /** Requests a TPP may put to one PSU in 24 hours, over all consents. */
        const val PER_PSU = 10
        const val PER_CONSENT = 3

        const val LOCK = "SELECT 1 FROM pg_advisory_xact_lock(hashtextextended($1, 0))"

        const val RESERVE = """
            INSERT INTO consent_authorisation (id, tpp_id, party_id, consent_id, created_at)
            SELECT $1::uuid, $2::varchar, $3::varchar, $4::uuid, clock_timestamp()
            WHERE (
                SELECT count(*) FROM consent_authorisation
                WHERE tpp_id = $2::varchar AND party_id = $3::varchar
                  AND created_at > clock_timestamp() - INTERVAL '24 hours'
            ) < $5::integer AND (
                SELECT count(*) FROM consent_authorisation
                WHERE consent_id = $4::uuid AND created_at > clock_timestamp() - INTERVAL '24 hours'
            ) < $6::integer
        """

        // sca-service returns the same challenge while it is open, so several rows can name one.
        const val CHALLENGES = """
            SELECT challenge_id FROM consent_authorisation
            WHERE consent_id = $1 AND challenge_id IS NOT NULL
            GROUP BY challenge_id ORDER BY max(created_at) DESC LIMIT 5
        """
    }
}
