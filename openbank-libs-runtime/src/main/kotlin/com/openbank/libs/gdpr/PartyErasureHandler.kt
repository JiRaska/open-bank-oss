// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.libs.gdpr

import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.openbank.libs.messaging.EventRetry
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** `PARTY_ERASED` as party-service publishes it on `openbank.party.events`. */
data class PartyErased(val partyId: UUID, val erasedAt: Instant)

/**
 * The part every `PARTY_ERASED` consumer shares: read the event, erase, publish the outcome.
 *
 * [handle] returns only after [publish] has completed, and the caller acks when it returns. So an
 * erasure whose outcome was not published is delivered again, which is why `erase` must be idempotent.
 * A failure is retried and rethrown; the channel must have a dead-letter topic (#5745).
 *
 * An unreadable event is acked: it fails the same way on every delivery. A `PARTY_ERASED` without a
 * usable party id or time is NOT acked, because that is a lost erasure and not noise.
 */
class PartyErasureHandler(
    private val service: String,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val log: Logger = Logger.getLogger(PartyErasureHandler::class.java),
) {
    suspend fun handle(
        payload: String,
        erase: suspend (PartyErased) -> List<ErasureItem>,
        publish: suspend (String) -> Unit,
    ) {
        val event = parse(payload) ?: return
        EventRetry.withRetry(log, "PARTY_ERASED in $service", event.partyId) {
            val report = ErasureReport(service, event.partyId, event.erasedAt, clock.instant(), erase(event))
            publish(ErasureReportJson.write(mapper, report))
            log.infof(
                "PARTY_ERASED handled by %s: %s",
                service,
                report.items.joinToString { "${it.dataset}=${it.action}(${it.records})" },
            )
        }
    }

    private fun parse(payload: String): PartyErased? {
        val node = try {
            mapper.readTree(payload)
        } catch (e: JacksonException) {
            // The parser's message quotes the payload, so only the exception type is logged.
            log.errorf("Unreadable party event (length %d, %s), skipping", payload.length, e.javaClass.simpleName)
            return null
        }
        if (node.path("eventType").asText() != "PARTY_ERASED") return null
        return PartyErased(
            partyId = UUID.fromString(node.required("partyId").asText()),
            erasedAt = Instant.parse(node.required("erasedAt").asText()),
        )
    }
}

/** The wire form of an [ErasureReport] on [TOPIC]. Unknown fields are ignored; an unknown action is not. */
object ErasureReportJson {
    const val TOPIC = "openbank.party.erasure-outcomes"
    const val EVENT_TYPE = "PartyErasureReported"

    fun write(mapper: ObjectMapper, report: ErasureReport): String = mapper.createObjectNode().apply {
        put("eventType", EVENT_TYPE)
        put("service", report.service)
        put("partyId", report.partyId.toString())
        put("erasedAt", report.erasedAt.toString())
        put("occurredAt", report.reportedAt.toString())
        val items = putArray("items")
        report.items.forEach { write(items.addObject(), it) }
    }.toString()

    private fun write(node: ObjectNode, item: ErasureItem) {
        node.put("dataset", item.dataset)
        node.put("action", item.action.name)
        node.put("records", item.records)
        item.basis?.let { node.put("basis", it) }
        item.retainUntil?.let { node.put("retainUntil", it.toString()) }
    }

    fun read(mapper: ObjectMapper, payload: String): ErasureReport {
        val node = mapper.readTree(payload)
        require(node.path("eventType").asText() == EVENT_TYPE) { "not an erasure report" }
        return ErasureReport(
            service = node.required("service").asText(),
            partyId = UUID.fromString(node.required("partyId").asText()),
            erasedAt = Instant.parse(node.required("erasedAt").asText()),
            reportedAt = Instant.parse(node.required("occurredAt").asText()),
            items = node.required("items").map(::item),
        )
    }

    private fun item(node: JsonNode) = ErasureItem(
        dataset = node.required("dataset").asText(),
        action = ErasureAction.valueOf(node.required("action").asText()),
        records = node.required("records").asLong(),
        basis = node.path("basis").asText(null),
        retainUntil = node.path("retainUntil").asText(null)?.let(LocalDate::parse),
    )
}
