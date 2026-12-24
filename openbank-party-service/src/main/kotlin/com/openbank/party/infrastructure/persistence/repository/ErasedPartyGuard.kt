// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.party.domain.model.ErasedPartyException
import com.openbank.party.domain.model.PartyStatus
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/**
 * Runs [write] in one transaction, or refuses it when one of [partyIds] is erased. It takes the row lock that
 * the erasure takes, so a write either commits before the erasure, which then removes it, or sees that the
 * party is gone.
 *
 * The marker is the status that [PartyRepositoryImpl.anonymize] leaves. Nothing else sets CLOSED (ADR-0270
 * keeps it that way), and unlike a row in `party_erasure_requests` it is there for every erasure ever made.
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
    session.createNativeQuery(LOCK, String::class.java).setParameter(1, id).resultList
        .invoke { status -> if (PartyStatus.CLOSED.name in status) throw ErasedPartyException() }
        .replaceWithVoid()

// NO KEY: it waits for the erasure but not for the foreign key check of an unrelated insert.
private const val LOCK = "SELECT status FROM parties WHERE party_id = ?1 FOR NO KEY UPDATE"
