// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.application

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.audit.domain.model.AttributionSource
import com.openbank.audit.domain.model.AuditEntry
import com.openbank.audit.domain.model.OccurredAtSource
import com.openbank.audit.infrastructure.persistence.AuditRepository
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Persist a typed operational-resilience event before acknowledging Kafka delivery. */
@ApplicationScoped
class OperationalResilienceAuditConsumer(
    private val mapper: ObjectMapper,
    private val repository: AuditRepository,
    private val clock: Clock,
) {
    @Incoming("operational-resilience-events-in")
    suspend fun consume(message: Message<String>) {
        persist(message.payload)
        Uni.createFrom().completionStage(message.ack()).awaitSuspending()
    }

    internal suspend fun persist(payload: String) {
        require(payload.toByteArray(Charsets.UTF_8).size <= MAX_PAYLOAD_BYTES) { "Event is oversized" }
        val node = mapper.readTree(payload)
        require(
            node.isObject && node.path("schemaVersion").isIntegralNumber && node.path("schemaVersion").intValue() == 1,
        )
        val eventId = UUID.fromString(requiredText(node, "eventId"))
        val aggregateId = UUID.fromString(requiredText(node, "aggregateId"))
        val type = requiredText(node, "eventType")
        val requiredFields = EVENT_FIELDS[type] ?: throw IllegalArgumentException("Unsupported event type")
        require(requiredFields.all { node.hasNonNull(it) }) { "Missing event details" }
        if (type.startsWith("entity-grant.")) require(requiredText(node, "grantId") == aggregateId.toString())
        if (type.startsWith("bia.")) {
            require(requiredText(node, "assessmentId") == aggregateId.toString())
            require(node.path("revision").isIntegralNumber && node.path("revision").longValue() > 0)
            requiredText(node, "entityId")
            requiredText(node, "establishmentId")
            require(requiredText(node, "action") == type.removePrefix("bia.").uppercase())
        }
        if (type.startsWith("RegimeActivation")) {
            val proposal = node.path("proposal")
            require(proposal.isObject && proposal.path("revision").isIntegralNumber)
            require(requiredText(proposal.path("proposal"), "id") == aggregateId.toString())
        }
        if (type == "RegimeEvaluationRecorded") {
            require(requiredText(node, "evaluationId") == aggregateId.toString())
            require(node.path("scope").isObject)
            requiredText(node.path("scope"), "entityId")
            requiredText(node.path("scope"), "establishmentId")
            requiredText(node.path("scope"), "arrangementId")
            require(requiredText(node, "resultHash").matches(Regex("[0-9a-f]{64}")))
            require(node.path("outcomeCount").isIntegralNumber && node.path("outcomeCount").longValue() >= 0)
            requiredText(node, "snapshotId")
            Instant.parse(requiredText(node, "asOf"))
        }
        val actor = requiredText(node, "actor")
        requiredText(node, "actorPersonId")
        val occurredAt = Instant.parse(requiredText(node, "occurredAt"))
        repository.save(
            AuditEntry(
                id = eventId,
                eventType = type,
                aggregateType = "OPERATIONAL_RESILIENCE",
                aggregateId = aggregateId.toString(),
                actorId = actor,
                actorType = "HUMAN",
                payload = payload,
                sourceService = "operational-resilience-service",
                correlationId = null,
                occurredAt = occurredAt,
                recordedAt = clock.instant(),
                occurredAtSource = OccurredAtSource.EVENT,
                sourceServiceSource = AttributionSource.TOPIC,
            ),
        )
    }

    private fun requiredText(node: JsonNode, field: String): String {
        val value = node.required(field)
        require(value.isTextual && value.textValue().isNotBlank()) { "Invalid event field" }
        return value.textValue()
    }

    companion object {
        private const val MAX_PAYLOAD_BYTES = 65536
        private val EVENT_FIELDS = mapOf(
            "entity-grant.proposed" to setOf("grantId"),
            "entity-grant.approved" to setOf("grantId"),
            "entity-grant.revoked" to setOf("grantId"),
            "bia.submit" to setOf("assessmentId", "revision", "entityId", "establishmentId", "action"),
            "bia.approve" to setOf("assessmentId", "revision", "entityId", "establishmentId", "action"),
            "RegimeActivationProposed" to setOf("proposal"),
            "RegimeActivationApproved" to setOf("proposal"),
            "RegimeActivationExecuted" to setOf("proposal"),
            "RegimeEvaluationRecorded" to
                setOf("evaluationId", "scope", "snapshotId", "asOf", "resultHash", "outcomeCount"),
        )
    }
}
