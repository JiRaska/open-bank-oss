// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.persistence.repository

import com.openbank.balance.application.port.out.BookedMovementReadPort
import com.openbank.balance.domain.model.BookedMovement
import com.openbank.balance.infrastructure.persistence.entity.LedgerProjectionEventEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate
import java.util.UUID

@ApplicationScoped
class BookedMovementReadPortImpl : BookedMovementReadPort {

    override suspend fun listBookedMovements(
        accountId: UUID,
        currency: String,
        from: LocalDate,
        to: LocalDate,
        limit: Int,
        offset: Int,
    ): List<BookedMovement> = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createQuery(
                "from LedgerProjectionEventEntity e where e.accountId = :acct and e.currency = :ccy " +
                    "and e.entryDate >= :from and e.entryDate <= :to " +
                    // Total order for offset paging: the primary key is (journal_entry_id, account_id,
                    // currency) and the last two are fixed by the filter, so journalEntryId is the row
                    // key and the final sort key - no two rows can tie.
                    "order by e.entryDate, e.journalEntryId",
                LedgerProjectionEventEntity::class.java,
            )
                .setParameter("acct", accountId)
                .setParameter("ccy", currency)
                .setParameter("from", from)
                .setParameter("to", to)
                .setFirstResult(offset)
                .setMaxResults(limit)
                .resultList
        }
    }.awaitSuspending().map { BookedMovement(it.journalEntryId, it.transactionId, it.entryDate, it.delta) }
}
