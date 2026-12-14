// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.interest.infrastructure.outbox

import com.openbank.interest.application.port.out.InterestOutboxRepository
import com.openbank.interest.infrastructure.kafka.KafkaInterestOutboxEventPublisher
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxRepository
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout

/**
 * Drains the interest transactional outbox to Kafka (ADR-0050 / ADR-0049 D3).
 *
 * Extends [AbstractOutboxDispatcher] for the shared dispatch loop. The [dispatch] method carries
 * the `@Scheduled` annotation so the CDI proxy intercepts on the concrete bean (ADR-0013). The
 * `dispatchEnabled` guard lets GitOps enable draining per-environment without a redeploy.
 *
 * **N4 — cross-pod row claim (#1201).** `concurrentExecution = SKIP` only prevents in-JVM
 * overlap; it does not stop two pods from both running this scheduled method. `replicas: 1` is
 * steady-state only — an Argo Rollouts canary window runs the old and new pod simultaneously for
 * the whole rollout duration, and both dispatch on their own tick. `InterestOutboxRepositoryImpl`
 * therefore implements [OutboxRepository.claimProcessable] as an atomic `FOR UPDATE SKIP LOCKED`
 * claim, not the unclaimed-peek default, so two concurrently running pods can never both select
 * and publish the same row. Resilience policies ([CircuitBreaker], [Retry],
 * [Timeout]) are applied on [publishWithResilience], which is called as a cross-bean CDI call
 * through the proxy.
 */
@ApplicationScoped
class InterestOutboxDispatcher(
    private val repo: InterestOutboxRepository,
    private val publisher: KafkaInterestOutboxEventPublisher,
    private val recordOnly: InterestRecordOnlyOutbox,
    @ConfigProperty(name = "openbank.outbox.dispatch-enabled", defaultValue = "false")
    private val dispatchEnabled: Boolean,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {

    override val outboxRepository: OutboxRepository get() = repo
    override val outboxEventPublisher: OutboxEventPublisher get() = publisher

    @Scheduled(
        every = "\${openbank.outbox.poll-interval:5s}",
        delayed = "\${openbank.outbox.initial-delay:5s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "interest-outbox-dispatcher",
    )
    @Bulkhead(1)
    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000)
    @Retry(maxRetries = 2, delay = 200, jitter = 100)
    @Timeout(30000)
    suspend fun dispatch() {
        if (dispatchEnabled) dispatchScheduledBatch()
    }

    /** Exposed for ITs: drives one dispatch cycle without the `@Scheduled` / resilience annotations. */
    public override suspend fun dispatchScheduledBatch() = super.dispatchScheduledBatch()

    @Bulkhead(1)
    @CircuitBreaker(
        requestVolumeThreshold = 10,
        failureRatio = 0.5,
        delay = 5000,
        skipOn = [TerminalRecordOnlyFailure::class],
    )
    @Retry(maxRetries = 2, delay = 200, jitter = 100, abortOn = [TerminalRecordOnlyFailure::class])
    @Timeout(3000)
    override suspend fun publishWithResilience(entry: OutboxEntry) {
        if (entry.eventType == InterestRecordOnlyOutbox.EVENT_TYPE) {
            recordOnly.record(entry)
        } else {
            publisher.publish(entry)
        }
    }
}
