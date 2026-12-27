// SPDX-License-Identifier: Apache-2.0

package com.openbank.swift.infrastructure.persistence.repository

import com.openbank.swift.application.port.out.SwiftSchemeDispatchQuery
import com.openbank.swift.domain.model.SwiftMessageType
import com.openbank.swift.domain.model.SwiftStatus
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant

@ApplicationScoped
class SwiftSchemeDispatchQueryImpl : SwiftSchemeDispatchQuery {
    /** A message without a claim was never handed to the scheme, so it is not part of the result. */
    override suspend fun oldestHeldAt(): Instant? = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createQuery(
                "select p.schemeDispatchedAt from SwiftMessageEntity p where p.messageType = :type " +
                    "and p.status = :status and p.schemeDispatchedAt is not null order by p.schemeDispatchedAt",
                Instant::class.java,
            ).setParameter("type", SwiftMessageType.MT103)
                .setParameter("status", SwiftStatus.VALIDATED)
                .setMaxResults(1)
                .resultList
        }
    }.awaitSuspending().firstOrNull()
}
