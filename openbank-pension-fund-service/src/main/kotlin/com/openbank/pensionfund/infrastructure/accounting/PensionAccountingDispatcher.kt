// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.

package com.openbank.pensionfund.infrastructure.accounting

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxRepository
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.Timeout

@ApplicationScoped
class PensionAccountingDispatcher(
    private val repo: PensionAccountingOutbox,
    private val publisher: PensionFeePublisher,
    private val config: PensionAccountingConfig,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {
    private companion object {
        const val DISPATCH_TIMEOUT_MS = 30000L
        const val DELIVERY_TIMEOUT_MS = 15000L
    }

    override val service: String get() = "pension-fund-accounting"
    override val outboxRepository: OutboxRepository get() = repo
    override val outboxEventPublisher: OutboxEventPublisher get() = publisher

    // The publisher stores receipts through Panache, whose session lives on the Vert.x context that all
    // deliveries of one batch share. One row per claim keeps them apart; the drain loop takes the next.
    override val dispatchBatchSize: Int get() = 1

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Scheduled outbox drain limits each service instance to one batch at a time",
    )
    @Scheduled(
        every = "\${openbank.pension-fund.accounting.poll-interval:5s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "pension-accounting-delivery",
    )
    @Bulkhead(1)
    @Timeout(DISPATCH_TIMEOUT_MS)
    suspend fun dispatch() {
        if (config.deliveryEnabled()) dispatchScheduledBatch()
    }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Serial delivery keeps receipt writes on a single Panache session",
    )
    @Bulkhead(1)
    @Timeout(DELIVERY_TIMEOUT_MS)
    override suspend fun publishWithResilience(entry: OutboxEntry) = publisher.publish(entry)
}
