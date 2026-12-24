// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import com.openbank.libs.domain.error.Conflict
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * Stops a write that was already on its way from bringing an erased party back.
 *
 * A late event, a retried job or a request that read the party before the erasure can insert a row after it,
 * and the erasure never runs again. The service keeps the bare id of every party it has erased, in
 * `erased_parties(party_id uuid PRIMARY KEY, erased_at timestamptz NOT NULL)`, and asks before it inserts.
 *
 * Both sides take a lock on the party for the length of their transaction. So a write that came first is
 * committed before the erasure looks for rows, and a write that came second sees the marker.
 */
object ErasedParties {
    /** First step of an erasure, in its transaction. Repeating it changes nothing. */
    fun remember(session: Mutiny.Session, partyId: UUID): Uni<Void> = lock(session, partyId)
        .chain { _ ->
            session.createNativeQuery<Any>(
                "INSERT INTO erased_parties (party_id, erased_at) VALUES (?1, now()) ON CONFLICT DO NOTHING",
            ).setParameter(1, partyId).executeUpdate()
        }.replaceWithVoid()

    /**
     * Those of [partyIds] that are erased, for a caller that writes the others in the same transaction.
     * None of the others can be erased before that transaction ends.
     */
    fun erasedAmong(session: Mutiny.Session, partyIds: Collection<UUID>): Uni<Set<UUID>> {
        if (partyIds.isEmpty()) return Uni.createFrom().item(emptySet())
        // One order for everyone, so that two callers with the same parties cannot wait for each other.
        val ids = partyIds.map { it.toString() }.distinct().sorted().joinToString(",")
        return session.createNativeQuery(LOCK_ALL_SHARED, String::class.java).setParameter(1, ids).resultList
            // A statement of its own, for the same reason as in [marked].
            .chain { _ -> session.createNativeQuery(MARKED_AMONG, String::class.java).setParameter(1, ids).resultList }
            .map { found -> found.map(UUID::fromString).toSet() }
    }

    /** Runs [write] in the caller's transaction, or answers false and runs nothing if one of [partyIds] is erased. */
    fun unlessErased(session: Mutiny.Session, partyIds: Collection<UUID>, write: () -> Uni<*>): Uni<Boolean> =
        erasedAmong(session, partyIds).chain { erased ->
            if (erased.isNotEmpty()) Uni.createFrom().item(false) else write().map { true }
        }

    /** Like [unlessErased] for a caller that cannot go on without the write: throws [PartyErasedException]. */
    fun <T> refuseErased(session: Mutiny.Session, partyIds: Collection<UUID>, write: () -> Uni<T>): Uni<T> =
        erasedAmong(session, partyIds).chain { erased ->
            if (erased.isNotEmpty()) throw PartyErasedException() else write()
        }

    /** For skipping work early. Only [unlessErased] is safe against an erasure that runs at the same time. */
    suspend fun isErased(partyId: UUID): Boolean =
        Panache.withSession { Panache.getSession().flatMap { marked(it, partyId) } }.awaitSuspending()

    // A statement of its own: the marker has to be read after the lock is held, not in the same snapshot.
    private fun marked(session: Mutiny.Session, partyId: UUID): Uni<Boolean> = session.createNativeQuery(
        "SELECT count(*) FROM erased_parties WHERE party_id = ?1",
        java.lang.Long::class.java,
    ).setParameter(1, partyId).singleResult.map { it.toLong() > 0 }

    private fun lock(session: Mutiny.Session, partyId: UUID): Uni<String> = session.createNativeQuery(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('party-erasure:' || ?1, 0)) AS text)",
        String::class.java,
    ).setParameter(1, partyId.toString()).singleResult

    // The same key as in [lock]; unnest returns the ids in the order they were given.
    private const val LOCK_ALL_SHARED =
        "SELECT CAST(pg_advisory_xact_lock_shared(hashtextextended('party-erasure:' || id, 0)) AS text) " +
            "FROM unnest(string_to_array(?1, ',')) AS id"
    private const val MARKED_AMONG = "SELECT CAST(party_id AS text) FROM erased_parties " +
        "WHERE party_id = ANY (CAST(string_to_array(?1, ',') AS uuid[]))"
}

/** The write names an erased party. It fails the same way every time, so a consumer acks it. */
class PartyErasedException : Conflict("The party has been erased")
