// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.account.infrastructure.persistence.repository

import com.openbank.account.application.port.out.AccountRestrictionFailureStore
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock

@ApplicationScoped
class PanacheAccountRestrictionFailureStore(private val clock: Clock) : AccountRestrictionFailureStore {
    override suspend fun record(topic: String, partition: Int, offset: Long) {
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeQuery<Any>(
                    """
                    INSERT INTO account_restriction_source_failure (topic, source_partition, source_offset, failed_at)
                    VALUES (:topic, :partition, :offset, :failedAt)
                    ON CONFLICT (topic, source_partition, source_offset) DO NOTHING
                    """.trimIndent(),
                ).setParameter("topic", topic)
                    .setParameter("partition", partition)
                    .setParameter("offset", offset)
                    .setParameter("failedAt", clock.instant())
                    .executeUpdate()
            }
        }.awaitSuspending()
    }

    override suspend fun hasFailures(): Boolean = Panache.withSession {
        Panache.getSession().flatMap { session ->
            session.createNativeQuery<Boolean>(
                "SELECT EXISTS (SELECT 1 FROM account_restriction_source_failure)",
            ).singleResult
        }
    }.awaitSuspending()
}
