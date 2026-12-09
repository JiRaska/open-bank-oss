// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.application.mcp

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.AnalyticsConsumer
import com.openbank.analytics.application.EventAddress
import com.openbank.analytics.application.port.out.AnalyticsSink
import com.openbank.analytics.application.port.out.DeadLetterRecord
import com.openbank.analytics.application.port.out.DeadLetterSink
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.application.port.out.PartyRefDeriver
import com.openbank.libs.messaging.EventRetry
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.reactive.messaging.Incoming
import org.eclipse.microprofile.reactive.messaging.Message
import org.jboss.logging.Logger
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant

/**
 * Ingests the customer MCP channel (ADR-0384 D3) on its own channel, `mcp-channel-in`, separate from
 * `analytics-events-in` for two reasons: it is disabled until the crypto-shred prerequisite is
 * deployed ([McpIngestPrerequisite]), and nothing on it may reach the warehouse with a raw party id.
 *
 * Per record:
 *  1. Resolve the party's `party_ref` through [PartyRefDeriver] (the only key holder). An erased party
 *     yields `null`: the event is still counted, linked to nobody.
 *  2. Tool calls -> [McpToolCallSink] (`silver_mcp_tool_calls`, 90-day TTL). Lifecycle and proposal
 *     events -> bronze via the shared envelope mapping, with an allowlisted body.
 *  3. Before any write, the serialised output is scanned for the raw party id. A hit means some field
 *     carried it under a name the allowlist kept, and the record is quarantined — fail closed.
 *
 * Failure semantics follow [AnalyticsConsumer]: an un-projectable record is quarantined and ACKED
 * (a replay fails the same), a failed write or key-holder call is NACKED (the dependency is down, the
 * event is fine). Quarantined bodies are REDACTED to a content hash: the dead-letter binding is a log
 * line, and the raw record names the party.
 */
@ApplicationScoped
class McpChannelConsumer {

    @Inject lateinit var partyRefs: PartyRefDeriver

    @Inject lateinit var toolCalls: McpToolCallSink

    @Inject lateinit var sink: AnalyticsSink

    @Inject lateinit var deadLetters: DeadLetterSink

    @Inject lateinit var envelopes: AnalyticsConsumer

    @Inject lateinit var objectMapper: ObjectMapper

    @Inject lateinit var clock: Clock

    private val log = Logger.getLogger(McpChannelConsumer::class.java)

    @Incoming("mcp-channel-in")
    // Malformed facts and unavailable dependencies have opposite outcomes.
    @Suppress("TooGenericExceptionCaught", "ReturnCount")
    suspend fun consume(message: Message<String>) {
        val address = EventAddress.of(message)
        val topic = address.topic
        val parsed = try {
            val node = objectMapper.readTree(message.payload).takeIf { it.isObject } ?: error("not a JSON object")
            require(topic in McpChannel.TOPICS) { "record from unexpected topic" }
            if (topic == McpChannel.TOOL_CALLS) McpChannelProjection.validateToolCall(node)
            val raw = McpChannelProjection.rawPartyId(node)
            val canonical = raw?.let(McpChannelProjection::canonicalPartyId)
            require(raw == null || canonical != null) { "party id is not a canonical UUID" }
            Triple(node, raw, canonical)
        } catch (e: Exception) {
            return quarantine(message, "un-projectable MCP channel record: ${e.javaClass.simpleName}")
        }
        val (node, raw, canonical) = parsed
        if (!partyRefs.available) {
            // Second fence behind the startup prerequisite: never collect unshreddable party history.
            return settle(message, IllegalStateException("no party-ref key holder: refusing MCP channel ingest"))
        }

        try {
            val partyRef = canonical?.let { id ->
                EventRetry.withRetry(log, "mcp party-ref derivation", id) { partyRefs.deriveOrCreate(id) }
            }
            val written = if (topic == McpChannel.TOOL_CALLS) {
                writeToolCall(node, partyRef, raw, address)
            } else {
                writeBronze(topic!!, node, partyRef, raw, address)
            }
            if (!written) return quarantine(message, "raw party id survived projection")
        } catch (e: Exception) {
            log.errorf(e, "MCP channel write failed after retries, nacking (topic=%s)", topic)
            return settle(message, e)
        }
        settle(message)
    }

    /** `false` = the raw party id survived projection; nothing was written. */
    private suspend fun writeToolCall(node: JsonNode, partyRef: String?, raw: String?, address: EventAddress): Boolean {
        val row = McpChannelProjection.toolCall(node, partyRef, address.synthetic, Instant.now(clock))
        if (leaks(objectMapper.writeValueAsString(row), raw)) return false
        EventRetry.withRetry(log, "mcp tool-call write", row.eventId) { toolCalls.write(listOf(row)) }
        return true
    }

    /** `false` = the raw party id survived projection; nothing was written. */
    private suspend fun writeBronze(
        topic: String,
        node: JsonNode,
        partyRef: String?,
        raw: String?,
        address: EventAddress,
    ): Boolean {
        val body = McpChannelProjection.minimisedBody(topic, node, partyRef)
        val envelope = envelopes.toEnvelope(body, address)
            .let { if (it.actorId == raw) it.copy(actorId = null) else it }
        if (leaks(objectMapper.writeValueAsString(envelope), raw)) return false
        EventRetry.withRetry(log, "mcp channel bronze write", envelope.eventId) { sink.write(envelope) }
        return true
    }

    private fun leaks(serialised: String, raw: String?): Boolean =
        raw != null && serialised.contains(raw, ignoreCase = true)

    private suspend fun quarantine(message: Message<String>, why: String) {
        log.errorf("Quarantining MCP channel record: %s", why)
        val hash = sha256(message.payload)
        deadLetters.quarantine(
            DeadLetterRecord(hash, "<redacted: mcp channel record sha256=$hash>", why, Instant.now(clock)),
        )
        settle(message)
    }

    private suspend fun settle(message: Message<String>, cause: Throwable? = null) {
        val stage = if (cause == null) message.ack() else message.nack(cause)
        Uni.createFrom().completionStage(stage).awaitSuspending()
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}
