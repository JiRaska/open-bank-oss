// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.audit

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.AbstractClaimFencedOutboxRepository
import com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher
import com.openbank.libs.persistence.outbox.AbstractOutboxOldestAgeGauge
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.persistence.outbox.OutboxRepository
import com.openbank.libs.persistence.outbox.OutboxRepositoryV2
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.libs.persistence.outbox.PanacheClaimFencedOutboxEntityV2
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
import jakarta.enterprise.inject.Typed
import jakarta.persistence.Entity
import jakarta.persistence.Table
import org.apache.kafka.common.header.internals.RecordHeaders
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.Bulkhead
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Message
import java.time.Duration
import java.time.Instant

@Entity
@Table(name = "delegation_audit_outbox")
class DelegationAuditOutboxEntity : PanacheClaimFencedOutboxEntityV2()

@ApplicationScoped
class DelegationAuditRelayRepository :
    AbstractClaimFencedOutboxRepository<DelegationAuditOutboxEntity>(
        OutboxTableShape("delegation_audit_outbox", orderColumn = "chain_seq"),
        DelegationAuditOutboxEntity::class.java,
    ) {
    // A stranded link must keep later links behind it. Alert on age and back off while Kafka is down.
    override val maxAttempts: Int get() = Int.MAX_VALUE

    // Ordering is by sequence, while age is wall time. Include the head during Kafka retry backoff.
    override suspend fun oldestProcessableAge(now: Instant): Duration? {
        val oldest = Panache.withSession {
            Panache.getSession().chain { session ->
                session.createNativeQuery(
                    "SELECT created_at FROM delegation_audit_outbox WHERE status <> 'SENT' ORDER BY chain_seq LIMIT 1",
                    Instant::class.java,
                ).singleResultOrNull
            }
        }.awaitSuspending()
        return oldest?.let { Duration.between(it, now).coerceAtLeast(Duration.ZERO) }
    }
}

@Startup
@ApplicationScoped
class DelegationAuditOutboxAge(private val repo: DelegationAuditRelayRepository, metrics: DomainMetrics) :
    AbstractOutboxOldestAgeGauge(metrics) {
    // Concrete type, so a later second OutboxRepositoryV2 bean cannot make this injection ambiguous.
    override val repository: OutboxRepositoryV2 get() = repo
    override val service: String get() = SERVICE

    @PostConstruct
    fun register() = registerOldestAgeGauge()

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-audit-outbox-age",
    )
    suspend fun refresh() = refreshOldestAge()
}

@ApplicationScoped
// Typed to itself: the lifecycle dispatcher injects OutboxEventPublisher by interface, and a second
// bean of that type would make it ambiguous. Only DelegationAuditOutboxDispatcher uses this one.
@Typed(DelegationAuditTransport::class)
class DelegationAuditTransport(@Channel("delegation-audit-out") private val emitter: Instance<MutinyEmitter<String>>) :
    OutboxEventPublisher {
    override suspend fun publish(entry: OutboxEntry) {
        val headers = RecordHeaders()
        OutboxKafkaHeaders.headersFor(entry).forEach { (key, value) ->
            headers.add(key, value.toByteArray(Charsets.UTF_8))
        }
        val metadata = OutgoingKafkaRecordMetadata.builder<String>()
            .withKey(OutboxKafkaHeaders.partitionKey(entry))
            .withHeaders(headers)
            .build()
        emitter.get().sendMessage(Message.of(entry.payload).addMetadata(metadata)).awaitSuspending()
    }
}

/** `service` tag of the relay's metrics: distinct from the lifecycle outbox's series. */
internal const val SERVICE = "delegation-audit"

@ApplicationScoped
class DelegationAuditOutboxDispatcher(
    private val repository: DelegationAuditRelayRepository,
    private val transport: DelegationAuditTransport,
    @ConfigProperty(name = "openbank.outbox.dispatch-enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.outbox.poll-interval", defaultValue = "1s")
    override val dispatchPollInterval: Duration,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {
    override val service: String get() = SERVICE
    override val outboxRepository: OutboxRepository get() = repository
    override val outboxEventPublisher: OutboxEventPublisher get() = transport

    // The entire chain is one aggregate. A batch of one lets the shared drain loop continue after each ACK.
    override val dispatchBatchSize: Int get() = 1

    @Scheduled(
        every = "\${openbank.outbox.poll-interval:1s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "delegation-audit-relay",
    )
    @Bulkhead(1)
    @CircuitBreaker
    @Retry(maxRetries = 2)
    @Timeout(BATCH_TIMEOUT_MS)
    suspend fun dispatch() {
        if (enabled) dispatchScheduledBatch()
    }

    @Bulkhead(1)
    @CircuitBreaker
    @Retry(maxRetries = 2)
    @Timeout(SEND_TIMEOUT_MS)
    override suspend fun publishWithResilience(entry: OutboxEntry) = transport.publish(entry)

    private companion object {
        const val BATCH_TIMEOUT_MS = 30_000L
        const val SEND_TIMEOUT_MS = 5_000L
    }
}
