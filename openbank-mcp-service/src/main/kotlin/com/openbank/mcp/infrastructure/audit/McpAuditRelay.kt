// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.audit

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
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Instance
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
@Table(name = "mcp_audit_outbox")
class McpAuditOutboxEntity : PanacheClaimFencedOutboxEntityV2()

@ApplicationScoped
class McpAuditRelayRepository :
    AbstractClaimFencedOutboxRepository<McpAuditOutboxEntity>(
        OutboxTableShape("mcp_audit_outbox", orderColumn = "chain_seq"),
        McpAuditOutboxEntity::class.java,
    ) {
    // A stranded link must keep later links behind it. Alert on age and back off while Kafka is down.
    override val maxAttempts: Int get() = Int.MAX_VALUE

    // Ordering is by sequence, while age is wall time. Include the head during Kafka retry backoff.
    override suspend fun oldestProcessableAge(now: Instant): Duration? {
        val oldest = Panache.withSession {
            Panache.getSession().chain { session ->
                session.createNativeQuery(
                    "SELECT created_at FROM mcp_audit_outbox WHERE status <> 'SENT' ORDER BY chain_seq LIMIT 1",
                    Instant::class.java,
                ).singleResultOrNull
            }
        }.awaitSuspending()
        return oldest?.let { Duration.between(it, now).coerceAtLeast(Duration.ZERO) }
    }
}

@Startup
@ApplicationScoped
class McpAuditOutboxAge(private val repo: McpAuditRelayRepository, metrics: DomainMetrics) :
    AbstractOutboxOldestAgeGauge(metrics) {
    // Concrete type: the tool-call outbox is a second OutboxRepositoryV2 bean, so the interface is ambiguous.
    override val repository: OutboxRepositoryV2 get() = repo
    override val service: String get() = "mcp"

    @PostConstruct
    fun register() = registerOldestAgeGauge()

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "mcp-audit-outbox-age",
    )
    suspend fun refresh() = refreshOldestAge()
}

@ApplicationScoped
class McpAuditTransport(@Channel("mcp-audit-out") private val emitter: Instance<MutinyEmitter<String>>) :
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

@ApplicationScoped
class McpAuditOutboxDispatcher(
    private val repository: McpAuditRelayRepository,
    private val transport: McpAuditTransport,
    @ConfigProperty(name = "openbank.outbox.dispatch-enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.outbox.poll-interval", defaultValue = "1s")
    override val dispatchPollInterval: Duration,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {
    override val service: String get() = "mcp"
    override val outboxRepository: OutboxRepository get() = repository
    override val outboxEventPublisher: OutboxEventPublisher get() = transport

    // The entire chain is one aggregate. A batch of one lets the shared drain loop continue after each ACK.
    override val dispatchBatchSize: Int get() = 1

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Scheduled outbox drain limits each service instance to one batch at a time",
    )
    @Scheduled(
        every = "\${openbank.outbox.poll-interval:1s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "mcp-audit-relay",
    )
    @Bulkhead(1)
    @CircuitBreaker
    @Retry(maxRetries = 2)
    @Timeout(BATCH_TIMEOUT_MS)
    suspend fun dispatch() {
        if (enabled) dispatchScheduledBatch()
    }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Outbox publisher limits delivery to one in-flight event per instance",
    )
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
