// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.delegation.infrastructure.messaging

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.delegation.domain.event.APPROVAL_EVENT_TYPES
import com.openbank.delegation.domain.event.DelegationSpendReservationStateChanged
import com.openbank.delegation.domain.event.McpClientLifecycleEvents
import com.openbank.delegation.domain.event.McpGrantValidityShortened
import com.openbank.delegation.domain.event.McpSpendingMandateChanged
import com.openbank.delegation.domain.event.PaymentProposalEvents
import com.openbank.delegation.infrastructure.audit.PaymentProposalAudit
import com.openbank.libs.persistence.outbox.OutboxEntry
import com.openbank.libs.persistence.outbox.OutboxEventPublisher
import com.openbank.libs.persistence.outbox.OutboxKafkaHeaders
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.smallrye.reactive.messaging.MutinyEmitter
import io.smallrye.reactive.messaging.kafka.api.OutgoingKafkaRecordMetadata
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.apache.kafka.common.header.internals.RecordHeaders
import org.eclipse.microprofile.reactive.messaging.Channel
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.util.UUID

@ApplicationScoped
class KafkaDelegationOutboxEventPublisher(
    @Channel("delegation-events-out") private val delegationEventsEmitter: MutinyEmitter<String>,
    @Channel("spend-reservation-state-out") private val spendReservationStateEmitter: MutinyEmitter<String>,
    @Channel("approval-group-revisions-out") private val approvalGroupRevisionEmitter: MutinyEmitter<String>,
    private val objectMapper: ObjectMapper,
    @Channel("approval-events-out") private val approvalEventsEmitter: MutinyEmitter<String>,
) : OutboxEventPublisher {

    /**
     * ADR-0383 D6 proposal lifecycle, on its own topic so no existing delegation consumer (the
     * account/card/context projections) ever sees an event type it does not know. Field-injected
     * so the existing constructor — and every test that builds this class by hand — is unchanged.
     */
    @Inject
    @Channel("payment-proposal-events-out")
    lateinit var paymentProposalEventsEmitter: MutinyEmitter<String>

    /**
     * ADR-0384 D2 MCP_CLIENT connection lifecycle and client kill-switch facts, on their own topic
     * so `openbank.delegation.events` (PARTY grantees only, six consumers, pinned Pacts) never
     * carries a grantee class its consumers do not model.
     */
    @Inject
    @Channel("mcp-client-events-out")
    lateinit var mcpClientEventsEmitter: MutinyEmitter<String>

    /** ADR-0323 / ADR-0401 D5: hash-linked audit envelopes, on their own topic for audit-service. */
    @Inject
    @Channel("delegation-audit-out")
    lateinit var auditChainEmitter: MutinyEmitter<String>

    override suspend fun publish(entry: OutboxEntry) {
        val kafkaHeaders = RecordHeaders()
        OutboxKafkaHeaders.headersFor(entry).forEach { (k, v) -> kafkaHeaders.add(k, v.toByteArray()) }
        val meta = OutgoingKafkaRecordMetadata.builder<String>()
            .withKey(partitionKey(entry))
            .withHeaders(kafkaHeaders)
            .build()
        // A chained audit envelope is sent BYTE-IDENTICAL: the stored record must be the exact bytes
        // the producer hashed (ADR-0323), and it already carries sourceService. Re-serialising it here
        // could change those bytes (e.g. Jackson's escapes differ from canonical JSON's).
        val payload =
            if (entry.eventType in PaymentProposalAudit.OPERATIONS) entry.payload else withSourceService(entry.payload)
        emitterFor(entry).sendMessage(Message.of(payload).addMetadata(meta)).awaitSuspending()
    }

    private fun emitterFor(entry: OutboxEntry): MutinyEmitter<String> = when (entry.eventType) {
        DelegationSpendReservationStateChanged.EVENT_TYPE -> spendReservationStateEmitter

        // ADR-0312 business-signing lifecycle: its own topic, consumed by notification-service.
        in APPROVAL_EVENT_TYPES -> approvalEventsEmitter

        in APPROVAL_GROUP_EVENT_TYPES -> approvalGroupRevisionEmitter
        in PaymentProposalEvents.TOPIC_EVENT_TYPES -> paymentProposalEventsEmitter
        in McpClientLifecycleEvents.EVENT_TYPES -> mcpClientEventsEmitter
        in PaymentProposalAudit.OPERATIONS -> auditChainEmitter

        // ADR-0400 D8: same topic as the proposals it governs; unknown to every older consumer there.
        McpSpendingMandateChanged.EVENT_TYPE, McpGrantValidityShortened.EVENT_TYPE -> paymentProposalEventsEmitter

        else -> delegationEventsEmitter
    }

    private fun partitionKey(entry: OutboxEntry): String = when {
        entry.eventType == DelegationSpendReservationStateChanged.EVENT_TYPE -> reservationCompactionKey(entry)
        entry.eventType in APPROVAL_GROUP_EVENT_TYPES -> approvalGroupRevisionCompactionKey(entry)
        else -> OutboxKafkaHeaders.partitionKey(entry)
    }

    private fun approvalGroupRevisionCompactionKey(entry: OutboxEntry): String {
        val payload = parseObjectPayload(entry, "approval-group revision")
        val revision = requiredPositiveRevision(payload, "revision", "approval-group revision")
        return "${entry.aggregateId}:$revision"
    }

    private fun reservationCompactionKey(entry: OutboxEntry): String {
        val payload = parseObjectPayload(entry, "reservation state")
        val reservationId = runCatching { UUID.fromString(payload.required("reservationId").textValue()) }
            .getOrElse { throw IllegalArgumentException("reservation state reservationId is not a UUID", it) }
        require(reservationId == entry.aggregateId) { "reservationId must equal outbox aggregateId" }
        val revision = requiredPositiveRevision(payload, "reservationVersion", "reservation state")
        return DelegationSpendReservationStateChanged.compactionKey(reservationId, revision)
    }

    private fun parseObjectPayload(entry: OutboxEntry, label: String): ObjectNode {
        val payload = try {
            objectMapper.readTree(entry.payload)
        } catch (exception: JsonProcessingException) {
            throw IllegalArgumentException("$label payload is not valid JSON", exception)
        }
        require(payload is ObjectNode) { "$label payload must be a JSON object" }
        return payload
    }

    private fun requiredPositiveRevision(payload: ObjectNode, field: String, label: String): Long {
        val revision = payload.required(field)
        require(revision.isIntegralNumber && revision.canConvertToLong()) {
            "$label $field must be an integer"
        }
        return revision.longValue().also { require(it >= 1) { "$label $field must be positive" } }
    }

    /**
     * Stamps the producer's own name onto the outgoing payload as `sourceService`.
     *
     * WHY HERE AND NOT ON THE EVENT TYPE. audit-service resolves attribution strongest-claim-first:
     * a `sourceService` on the event body is `AttributionSource.EVENT`, and without it the row falls
     * back to the topic ladder (`TopicAttribution`) and is recorded as `AttributionSource.TOPIC` --
     * a value DERIVED from the topic name rather than STATED by the producer. Both spell
     * "delegation-service" today, so this is not a wrong value being corrected; it is an inferred one
     * becoming a declared one. That distinction cannot be repaired later: `audit_entries` is
     * append-only AT THE DATABASE (V2's rules are `DO INSTEAD NOTHING`, so a normalising UPDATE
     * touches zero rows and REPORTS SUCCESS) and `source_service` is chain-hashed into
     * `record_hash`. Every day the field is absent produces rows whose attribution is permanently
     * inferred, so the fix is forward-only by construction.
     *
     * The stamp lives on the publisher, not on each event data class, because this module has no
     * shared event supertype -- a per-class field would have to be repeated on every event type and
     * silently omitted by the next one added. The channel has exactly one exit and this is it.
     *
     * The literal key matters: the payload is a serialised data class, so the wire key exists only
     * as a Kotlin property name at runtime and a quoted-string probe over this module finds nothing.
     * Writing it through an ObjectNode is what makes the claim greppable by a quoted-key probe as
     * well as visible to one that reads the emitting type -- the fleet has both, and a claim only
     * one of them can see is a claim that gets miscounted.
     *
     * A payload that is not a JSON object is emitted unchanged and logged: this is the money path,
     * and refusing to publish would be a strictly worse failure than an unattributed row.
     */
    private fun withSourceService(payload: String): String = try {
        when (val node = objectMapper.readTree(payload)) {
            is ObjectNode -> objectMapper.writeValueAsString(node.put("sourceService", SOURCE_SERVICE))
            else -> payload.also { log.warn("outbox payload is not a JSON object; emitting without sourceService") }
        }
    } catch (e: JsonProcessingException) {
        log.warn("outbox payload is not parseable JSON; emitting without sourceService", e)
        payload
    }

    companion object {
        /**
         * The module directory name minus the `openbank-` prefix -- the fleet's audit convention,
         * and the same spelling `TopicAttribution` already derives for this topic.
         */
        internal const val SOURCE_SERVICE = "delegation-service"

        private val APPROVAL_GROUP_EVENT_TYPES = setOf(
            "ApprovalGroupCreated",
            "ApprovalGroupRevised",
            "ApprovalGroupDeactivated",
        )

        private val log: Logger = Logger.getLogger(KafkaDelegationOutboxEventPublisher::class.java)
    }
}
