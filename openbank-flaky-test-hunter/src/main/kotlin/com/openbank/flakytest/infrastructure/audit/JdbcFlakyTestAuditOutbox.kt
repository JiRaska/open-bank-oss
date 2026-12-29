// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.

package com.openbank.flakytest.infrastructure.audit

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.audit.AuditEvent
import com.openbank.libs.audit.AuditEventPublisher
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.libs.persistence.outbox.AbstractPanacheOutboxRepository
import com.openbank.libs.persistence.outbox.OutboxMessage
import com.openbank.libs.persistence.outbox.OutboxStatus
import com.openbank.libs.persistence.outbox.OutboxTableShape
import com.openbank.libs.persistence.outbox.PanacheOutboxEntityV2
import io.quarkus.hibernate.reactive.panache.kotlin.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.kafka.Record
import jakarta.annotation.PostConstruct
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.enterprise.inject.Instance
import jakarta.inject.Inject
import jakarta.persistence.Entity
import jakarta.persistence.Table
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Emitter
import java.time.Duration
import java.time.Instant
import java.util.UUID

@Entity
@Table(name = "flakytest_audit_outbox")
class FlakyTestAuditOutboxEntity : PanacheOutboxEntityV2()

/** ADR-0327 kernel-owned claim, retry, acknowledgement and retention for the local audit handoff. */
@ApplicationScoped
class FlakyTestAuditOutbox @Inject constructor() :
    AbstractPanacheOutboxRepository<FlakyTestAuditOutboxEntity>(
        OutboxTableShape("flakytest_audit_outbox"),
        FlakyTestAuditOutboxEntity::class.java,
    ),
    PanacheRepository<FlakyTestAuditOutboxEntity> {

    data class Claimed(val eventId: UUID, val payload: String)

    suspend fun enqueue(eventId: UUID, payload: String) {
        // The internal aggregate is only a dispatch-ordering key. It never replaces the nullable
        // business aggregateId inside the audit envelope; each event is its own ordering head.
        val message = OutboxMessage(
            eventId = eventId,
            aggregateId = eventId,
            eventType = FlakyTestAuditEventEnvelope.EVENT_TYPE,
            payload = payload,
        )
        Panache.withTransaction { persist(message.toEntity()) }.awaitSuspending()
    }

    suspend fun claim(limit: Int): List<Claimed> = claimProcessable(limit).map {
        Claimed(it.eventId, it.payload)
    }

    suspend fun published(eventId: UUID) = markSent(eventId)

    suspend fun failed(eventId: UUID, error: String): OutboxStatus? = markFailed(eventId, error)
}

private fun OutboxMessage.toEntity(): FlakyTestAuditOutboxEntity = FlakyTestAuditOutboxEntity().also {
    it.eventId = eventId
    it.aggregateId = aggregateId
    it.eventType = eventType
    it.payload = payload
    it.status = OutboxStatus.PENDING.name
    it.attemptCount = 0
    it.synthetic = synthetic
    it.createdAt = createdAt
    it.updatedAt = createdAt
}

/** The fixed fields sent to the strict agent-audit consumer, merged with the operation payload. */
data class FlakyTestAuditEventEnvelope(
    val eventId: UUID,
    val eventType: String,
    val aggregateType: String,
    val aggregateId: String?,
    val actorId: String,
    val actorType: String,
    val sourceService: String,
    val correlationId: String?,
    val occurredAt: Instant,
    val channel: String?,
    val actChain: List<String>,
    val sessionId: String?,
    val result: String,
) {
    companion object {
        const val EVENT_TYPE = "flaky-test-hunter-audit-event"
    }
}

/** Replaces the log-only fallback with an acknowledged local durable handoff. */
@ApplicationScoped
@Alternative
@Priority(DurableFlakyTestAuditPublisher.ALTERNATIVE_PRIORITY)
class DurableFlakyTestAuditPublisher @Inject constructor(
    private val outbox: FlakyTestAuditOutbox,
    private val objectMapper: ObjectMapper,
) : AuditEventPublisher {
    override suspend fun publish(event: AuditEvent) {
        val envelope = FlakyTestAuditEventEnvelope(
            eventId = event.eventId,
            eventType = event.operation,
            aggregateType = event.resourceType,
            aggregateId = event.resourceId,
            actorId = event.actorId,
            actorType = event.actorType,
            sourceService = "flaky-test-hunter",
            correlationId = event.traceId,
            occurredAt = event.timestamp,
            channel = event.channel,
            actChain = event.actChain,
            sessionId = event.sessionId,
            result = event.result.name,
        )

        @Suppress("UNCHECKED_CAST")
        val envelopeFields = objectMapper.convertValue(envelope, Map::class.java) as Map<String, Any?>
        val payload = objectMapper.writeValueAsString(event.payload + envelopeFields)
        outbox.enqueue(event.eventId, payload)
    }

    companion object {
        const val ALTERNATIVE_PRIORITY = 100
    }
}

@Startup
@ApplicationScoped
class FlakyTestAuditOutboxDispatcher @Inject constructor(
    private val outbox: FlakyTestAuditOutbox,
    // A disabled outgoing channel has no connector; resolve its emitter only when enabled.
    @Channel("flaky-test-hunter-audit-events-out")
    private val emitter: Instance<Emitter<Record<String, String>>>,
    @ConfigProperty(name = "flakytest.audit.kafka.enabled", defaultValue = "false")
    private val enabled: Boolean,
    @ConfigProperty(name = "flakytest.audit.outbox.poll-interval", defaultValue = "5s")
    private val pollInterval: Duration,
) {
    @Inject
    lateinit var metrics: DomainMetrics

    private var liveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun registerHeartbeat() {
        if (enabled) {
            liveness = metrics.registerWorkflowLiveness("flaky-test-hunter-audit-outbox-dispatch", pollInterval)
        }
    }

    @Scheduled(
        every = "\${flakytest.audit.outbox.poll-interval:5s}",
        concurrentExecution = Scheduled.ConcurrentExecution.SKIP,
    )
    @Suppress("TooGenericExceptionCaught")
    suspend fun dispatch() {
        if (!enabled) return
        var allPublished = true
        val rows = outbox.claim(BATCH_SIZE)
        rows.forEach { row ->
            try {
                Uni.createFrom().completionStage(
                    emitter.get().send(Record.of(row.eventId.toString(), row.payload)),
                ).awaitSuspending()
                outbox.published(row.eventId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                allPublished = false
                val message = failure.message ?: failure.javaClass.simpleName
                outbox.failed(row.eventId, message)
            }
        }
        if (allPublished) liveness?.recordSuccess()
    }

    private companion object {
        const val BATCH_SIZE = 25
    }
}
