// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.openbank.account.application.port.out.ClientDocumentRepository
import com.openbank.account.application.port.out.ClientSuppliedDocument
import com.openbank.account.application.port.out.ProtectedAccountStatusReader
import com.openbank.account.application.port.out.ProtectionCandidate
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountClientDocumentEntity
import com.openbank.account.infrastructure.persistence.entity.ProtectedAccountRequestEntity
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.util.UUID

@ApplicationScoped
class ProtectedAccountStatusReaderImpl : ProtectedAccountStatusReader {
    override suspend fun accountParty(accountId: UUID): UUID? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery("select a.partyId from AccountEntity a where a.id = :id", UUID::class.java)
                .setParameter("id", accountId)
                .singleResultOrNull
        }
    }.awaitSuspending()

    override suspend fun partyKnown(partyId: UUID): Boolean = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "select count(a) from AccountEntity a where a.partyId = :p",
                Long::class.javaObjectType,
            )
                .setParameter("p", partyId)
                .singleResult
                .flatMap { accounts ->
                    if (accounts > 0) {
                        io.smallrye.mutiny.Uni.createFrom().item(true)
                    } else {
                        s.createSelectionQuery(
                            "select count(r) from ProtectedAccountRequestEntity r where r.partyId = :p",
                            Long::class.javaObjectType,
                        ).setParameter("p", partyId).singleResult.map { it > 0 }
                    }
                }
        }
    }.awaitSuspending()

    override suspend fun requestsOfParty(partyId: UUID): List<ProtectionCandidate> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createSelectionQuery(
                "from ProtectedAccountRequestEntity r where r.partyId = :p order by r.createdAt desc",
                ProtectedAccountRequestEntity::class.java,
            ).setParameter("p", partyId).setMaxResults(MAX_REQUESTS).resultList
        }
    }.awaitSuspending().map {
        ProtectionCandidate(it.id, it.partyId, it.status, it.accountId, it.establishedOn, it.createdAt)
    }

    private companion object {
        const val MAX_REQUESTS = 50
    }
}

@ApplicationScoped
class ClientDocumentRepositoryImpl : ClientDocumentRepository {
    override suspend fun append(document: ClientSuppliedDocument) {
        Panache.withTransaction {
            Panache.getSession().flatMap { s -> s.persist(ProtectedAccountClientDocumentEntity.from(document)) }
        }.awaitSuspending()
    }
}
