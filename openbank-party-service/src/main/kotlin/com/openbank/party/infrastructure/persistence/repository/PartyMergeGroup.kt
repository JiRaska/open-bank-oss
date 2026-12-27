// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.party.infrastructure.persistence.repository

import com.openbank.party.infrastructure.persistence.entity.PartyEntity
import io.smallrye.mutiny.Uni
import jakarta.persistence.LockModeType
import org.hibernate.reactive.mutiny.Mutiny
import java.util.UUID

/** The ids that merges have tied together. Runs in the caller's session. */
internal class PartyMergeGroup(private val session: Mutiny.Session) {
    fun of(partyId: UUID): Uni<Set<UUID>> =
        session.createNativeQuery(GROUP, UUID::class.java).setParameter(1, partyId).resultList.map { it.toSet() }

    /**
     * In the order Postgres gives the ids, as [storeForParty] does, so that two who lock more than one party
     * cannot block each other.
     */
    fun lock(ids: Set<UUID>): Uni<List<PartyEntity>> =
        session.createQuery("from PartyEntity where partyId in ?1 order by partyId", PartyEntity::class.java)
            .setParameter(1, ids.toList()).setLockMode(LockModeType.PESSIMISTIC_WRITE).resultList

    private companion object {
        // Follows `merged_into` both ways. UNION drops ids already found, so a cycle in the data still ends.
        const val GROUP = "WITH RECURSIVE same(id) AS (SELECT CAST(?1 AS uuid) UNION " +
            "SELECT CASE WHEN p.merged_into = same.id THEN p.party_id ELSE p.merged_into END " +
            "FROM same JOIN parties p ON p.merged_into = same.id " +
            "OR (p.party_id = same.id AND p.merged_into IS NOT NULL)) SELECT id FROM same"
    }
}
