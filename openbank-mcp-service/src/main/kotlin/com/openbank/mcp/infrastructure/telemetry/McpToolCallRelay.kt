// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.telemetry

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.persistence.outbox.AbstractClaimFencedOutboxRepository
import com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher
import com.openbank.libs.persistence.outbox.AbstractOutboxOldestAgeGauge
import com.openbank.libs.persistence.outbox.OutboxDispatch
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import com.openbank.libs.persistence.outbox.OutboxRepository
import com.openbank.libs.persistence.outbox.OutboxRepositoryV2
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.libs.persistence.outbox.PanacheClaimFencedOutboxEntityV2
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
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

/*
 * Relay for the ADR-0384 D2 tool-call fact. Same fleet outbox kernel as the audit relay beside it
 * (ADR-0013 / ADR-0050), with the differences telemetry allows: claim order is `created_at` (no
 * chain to keep), batches are the kernel default, and attempts are bounded, so a poison row dead-ends
 * as DEAD (counted by `openbank_outbox_dead_total{service="mcp-tool-call"}`) instead of stalling the
 * stream. SENT rows are purged by the fleet OutboxSentRetentionJob (ADR-0329) — this repository is
 * an OutboxRepositoryV2, which is the opt-in.
 */

@Entity
@Table(name = "mcp_tool_call_outbox")
class McpToolCallOutboxEntity : PanacheClaimFencedOutboxEntityV2()

@ApplicationScoped
class McpToolCallRelayRepository :
    AbstractClaimFencedOutboxRepository<McpToolCallOutboxEntity>(
        OutboxTableShape("mcp_tool_call_outbox"),
        McpToolCallOutboxEntity::class.java,
    )

@Startup
@ApplicationScoped
class McpToolCallOutboxAge(private val repo: McpToolCallRelayRepository, metrics: DomainMetrics) :
    AbstractOutboxOldestAgeGauge(metrics) {
    override val service: String get() = SERVICE
    override val repository: OutboxRepositoryV2 get() = repo

    @PostConstruct
    fun register() = registerOldestAgeGauge()

    @Scheduled(
        every = "30s",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "mcp-tool-call-outbox-age",
    )
    suspend fun refresh() = refreshOldestAge()

    internal companion object {
        /** Distinct from the audit relay's `mcp`, so the two outboxes never share a series. */
        const val SERVICE = "mcp-tool-call"
    }
}

@ApplicationScoped
class McpToolCallTransport(@Channel("mcp-tool-call-out") private val emitter: Instance<MutinyEmitter<String>>) :
    OutboxEventPublisher {
    override suspend fun publish(entry: OutboxEntry) {
        val headers = RecordHeaders()
        OutboxKafkaHeaders.headersFor(entry).forEach { (key, value) ->
            headers.add(key, value.toByteArray(Charsets.UTF_8))
        }
        // Kafka routes one party (aggregate id) to one partition. Relay retries may reorder facts.
        val metadata = OutgoingKafkaRecordMetadata.builder<String>()
            .withKey(OutboxKafkaHeaders.partitionKey(entry))
            .withHeaders(headers)
            .build()
        emitter.get().sendMessage(Message.of(entry.payload).addMetadata(metadata)).awaitSuspending()
    }
}

@ApplicationScoped
class McpToolCallOutboxDispatcher(
    private val repository: McpToolCallRelayRepository,
    private val transport: McpToolCallTransport,
    @ConfigProperty(name = "openbank.outbox.dispatch-enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "openbank.outbox.poll-interval", defaultValue = "1s")
    override val dispatchPollInterval: Duration,
    metrics: DomainMetrics,
) : AbstractOutboxDispatcher(metrics) {
    override val service: String get() = McpToolCallOutboxAge.SERVICE
    override val outboxRepository: OutboxRepository get() = repository
    override val outboxEventPublisher: OutboxEventPublisher get() = transport

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Scheduled outbox drain limits each service instance to one batch at a time",
    )
    @Scheduled(
        every = "\${openbank.outbox.poll-interval:1s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
        identity = "mcp-tool-call-relay",
    )
    @Bulkhead(1)
    @CircuitBreaker
    @Retry(maxRetries = 2)
    @Timeout(BATCH_TIMEOUT_MS)
    suspend fun dispatch() {
        if (enabled) dispatchScheduledBatch()
    }

    // The V2 kernel sends one batch concurrently; a per-call bulkhead of one would reject the batch.
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "Outbox publisher allows concurrent aggregate delivery")
    @Bulkhead(OutboxDispatch.SEND_CONCURRENCY)
    @CircuitBreaker
    @Retry(maxRetries = 2)
    @Timeout(SEND_TIMEOUT_MS)
    override suspend fun publishWithResilience(entry: OutboxEntry) = transport.publish(entry)

    private companion object {
        const val BATCH_TIMEOUT_MS = 30_000L
        const val SEND_TIMEOUT_MS = 5_000L
    }
}
