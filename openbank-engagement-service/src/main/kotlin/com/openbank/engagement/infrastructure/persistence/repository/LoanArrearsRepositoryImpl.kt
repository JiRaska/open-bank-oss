// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.engagement.infrastructure.persistence.repository

import com.openbank.engagement.application.port.out.LoanArrearsRepository
import com.openbank.engagement.infrastructure.persistence.entity.LoanArrearsObservationEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

@ApplicationScoped
class LoanArrearsRepositoryImpl :
    LoanArrearsRepository,
    PanacheRepository<LoanArrearsObservationEntity> {

    /**
     * Postgres `timestamptz` stores microseconds. Comparing a nanosecond instant with the value
     * read back would treat a replay as newer, so both the write and the comparison truncate.
     */
    override suspend fun record(loanId: UUID, partyId: UUID, overdue: Boolean, observedAt: Instant): Boolean {
        val at = observedAt.truncatedTo(ChronoUnit.MICROS)
        return Panache.withTransaction {
            find("loanId", loanId).firstResult().chain { existing ->
                storeIfNewer(existing, loanId, partyId, overdue, at)
            }.chain { _ ->
                count("partyId = ?1 and overdue = true", partyId).map { it > 0 }
            }
        }.awaitSuspending()
    }

    private fun storeIfNewer(
        existing: LoanArrearsObservationEntity?,
        loanId: UUID,
        partyId: UUID,
        overdue: Boolean,
        at: Instant,
    ): Uni<LoanArrearsObservationEntity> {
        if (existing != null && !at.isAfter(existing.observedAt)) {
            return Uni.createFrom().item(existing)
        }
        if (existing != null) {
            existing.partyId = partyId
            existing.overdue = overdue
            existing.observedAt = at
            return Panache.getSession().flatMap { it.merge(existing) }
        }
        val created = LoanArrearsObservationEntity()
        created.loanId = loanId
        created.partyId = partyId
        created.overdue = overdue
        created.observedAt = at
        return persist(created)
    }
}
