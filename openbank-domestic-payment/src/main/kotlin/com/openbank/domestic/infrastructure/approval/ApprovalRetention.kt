// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.approval

import com.openbank.libs.observability.DomainMetrics
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime

@ApplicationScoped
@Startup
@IfBuildProperty(name = "openbank.approval.store", stringValue = "postgres", enableIfMissing = false)
class ApprovalRetention(private val clock: Clock, metrics: DomainMetrics) {
    private val liveness = metrics.registerWorkflowLiveness(WORKFLOW_NAME, Duration.ofMinutes(1))

    // Keep an expired row for one day for operational inspection. Expiry itself is
    // enforced on every approval read and transition, independently of this cleanup.
    @Scheduled(every = "1m", identity = WORKFLOW_NAME, concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun purgeExpired() {
        val cutoff = OffsetDateTime.now(clock).minusDays(1)
        Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                session.createNativeMutationQuery(
                    """
                    DELETE FROM domestic_operator_approvals
                    WHERE id IN (
                        SELECT id FROM domestic_operator_approvals
                        WHERE expires_at < :cutoff
                        ORDER BY expires_at, id
                        LIMIT 500
                        FOR UPDATE SKIP LOCKED
                    )
                    """.trimIndent(),
                ).setParameter("cutoff", cutoff).executeUpdate()
            }
        }.awaitSuspending()
        liveness.recordSuccess()
    }

    private companion object {
        const val WORKFLOW_NAME = "domestic-approval-retention"
    }
}
