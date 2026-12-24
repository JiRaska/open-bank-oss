// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.party.domain.model.ErasedPartyException
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * Runs [write] in one transaction, or refuses it when one of [partyIds] is erased. It takes the row lock that
 * the erasure takes and reads the marker in a later statement, so a write either commits before the erasure,
 * which then removes it, or sees that the party is gone.
 */
internal fun <T> storeForParty(vararg partyIds: UUID, write: () -> Uni<T>): Uni<T> = Panache.withTransaction {
    Panache.getSession().flatMap { session ->
        // Lowest id first, as PartyMergeGroup.lock does.
        partyIds.distinct().sorted().fold(Uni.createFrom().voidItem()) { done, id ->
            done.chain { _ -> refuseErased(session, id) }
        }
    }.chain { _ -> write() }
}

private fun refuseErased(session: Mutiny.Session, id: UUID): Uni<Void> =
    session.createNativeQuery(LOCK, UUID::class.java).setParameter(1, id).resultList
        .chain { _ -> session.createNativeQuery(ERASED, UUID::class.java).setParameter(1, id).resultList }
        .invoke { erased -> if (erased.isNotEmpty()) throw ErasedPartyException() }
        .replaceWithVoid()

// NO KEY: it waits for the erasure but not for the foreign key check of an unrelated insert.
private const val LOCK = "SELECT party_id FROM parties WHERE party_id = ?1 FOR NO KEY UPDATE"
private const val ERASED = "SELECT party_id FROM party_erasure_requests WHERE party_id = ?1"
