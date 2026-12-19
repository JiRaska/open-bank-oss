// SPDX-License-Identifier: Apache-2.0
package com.openbank.audit.application

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.audit.infrastructure.persistence.PanacheAdminElevationWatermarkStore
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import java.util.UUID

internal const val LEGAL_PRODUCER = "legal-process-service"
internal const val GENESIS_HASH = "0000000000000000000000000000000000000000000000000000000000000000"

data class AdminElevationWatermark(val seq: Long, val hash: String)
data class AdminElevationCommitment(val eventId: UUID, val seq: Long, val previousHash: String, val hash: String)

internal interface AdminElevationWatermarkStore {
    suspend fun head(producer: String): AdminElevationWatermark?
    suspend fun advance(commitment: AdminElevationCommitment)
}

/** Strict ingest plus monotonic independent watermark, in the same transaction as the audit link. */
@ApplicationScoped
class AdminElevationAnchorService internal constructor(
    private val store: AdminElevationWatermarkStore,
    private val writer: suspend (String, suspend () -> Unit) -> Unit,
    private val readPayload: (String) -> AdminElevationCommitment = { parseCommitment(ObjectMapper(), it) },
) {
    @Inject
    constructor(
        panacheStore: PanacheAdminElevationWatermarkStore,
        auditConsumer: AuditConsumer,
        mapper: ObjectMapper,
    ) : this(
        panacheStore,
        { payload, afterSave -> auditConsumer.persist(payload, EventAddress.NONE, afterSave) },
        { payload -> parseCommitment(mapper, payload) },
    )

    suspend fun persist(payload: String) {
        val commitment = readPayload(payload)
        writer(payload) { store.advance(commitment) }
    }

    suspend fun head(producer: String): AdminElevationWatermark? {
        require(producer == LEGAL_PRODUCER) { "Unknown audit watermark producer" }
        return store.head(producer)
    }

    @Incoming("admin-elevation-audit-in")
    @Suppress("TooGenericExceptionCaught")
    suspend fun consume(message: Message<String>) {
        try {
            persist(message.payload)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            nackRouted(message, failure, ADMIN_ELEVATION_AUDIT_DLQ_TOPIC)
            return
        }
        Uni.createFrom().completionStage(message.ack()).awaitSuspending()
    }
}

internal const val ADMIN_ELEVATION_AUDIT_DLQ_TOPIC = "openbank.dlq.audit.admin-elevation-audit-in"

private fun parseCommitment(mapper: ObjectMapper, payload: String): AdminElevationCommitment {
    require(payload.length <= MAX_PAYLOAD_CHARS) { "Admin elevation commitment is too large" }
    val node = mapper.readTree(payload)
    require(node.isObject && node.size() == EXPECTED_FIELDS) { "Unexpected admin elevation commitment shape" }
    require(node.path("producer").asText() == LEGAL_PRODUCER && node.path("sourceService").asText() == LEGAL_PRODUCER)
    require(node.path("eventType").asText() == "ADMIN_ELEVATION_AUDIT_COMMITTED")
    require(node.path("schemaVersion").isInt && node.path("schemaVersion").intValue() == 1)
    require(node.path("aggregateType").asText() == "LEGAL_ADMIN_ELEVATION")
    val eventIdText = node.path("eventId").asText()
    val eventId = runCatching { UUID.fromString(eventIdText) }.getOrNull()
    require(eventId != null && eventId.toString() == eventIdText) { "Invalid admin elevation event ID" }
    val seqNode = node["seq"]
    require(seqNode != null && seqNode.isIntegralNumber && seqNode.canConvertToLong() && seqNode.longValue() > 0)
    val previous = node.path("prevHash").asText()
    val hash = node.path("hash").asText()
    require(HASH.matches(previous) && HASH.matches(hash)) { "Invalid admin elevation hash" }
    return AdminElevationCommitment(eventId, seqNode.longValue(), previous, hash)
}

private val HASH = Regex("[0-9a-f]{64}")
private const val EXPECTED_FIELDS = 14
private const val MAX_PAYLOAD_CHARS = 16_384
