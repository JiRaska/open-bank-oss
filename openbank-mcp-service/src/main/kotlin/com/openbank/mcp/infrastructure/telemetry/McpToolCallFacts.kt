// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.telemetry

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.mcp.application.McpToolCallFact
import com.openbank.mcp.application.protocol.ToolCallResult
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.transaction.Transactional
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.jboss.logging.Logger
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/**
 * Records one [McpToolCallFact] per customer-channel `tools/call` into `mcp_tool_call_outbox`
 * (ADR-0384 D2). The relay ([McpToolCallRelay]) publishes it to [McpToolCallFact.TOPIC].
 *
 * **No sampling.** Every call is written, success included: the warehouse's per-party abuse signals
 * and p95s (ADR-0384 D3) need exact counts, and a sampled success stream would understate exactly
 * the high-volume scraping it exists to show. The rate is already bounded upstream — the ADR-0383 D5
 * per-party/per-client limits cap calls before they get here — and a plain row takes no chain lock.
 *
 * **Never fails the call, never drops silently.** This is telemetry: a write failure must not turn a
 * served read into an error, so it is caught — and counted on
 * `openbank_mcp_tool_call_fact_dropped_total{reason}` (closed reason set), which is what makes the
 * loss visible. The exception text is not logged: it could echo the payload.
 */
@ApplicationScoped
class McpToolCallFacts(
    private val writer: McpToolCallFactWriter,
    private val mapper: ObjectMapper,
    registry: MeterRegistry,
    @ConfigProperty(name = "openbank.mcp.tool-call-facts.enabled", defaultValue = "true")
    private val enabled: Boolean,
) {
    private val clock: Clock = Clock.systemUTC()
    private val written = Counter.builder(METRIC_WRITTEN).register(registry)
    private val droppedWrite = Counter.builder(METRIC_DROPPED).tag("reason", "write_failed").register(registry)
    private val droppedDisabled = Counter.builder(METRIC_DROPPED).tag("reason", "disabled").register(registry)

    /** Record a call that ended before any tool ran (no party in the token, grant lookup failed). */
    fun recordUnresolved(
        clientId: String,
        tool: String,
        unavailable: Boolean,
        partyId: UUID?,
        startedAtNanos: Long,
        synthetic: Boolean,
    ) = record(
        McpToolCallFact(
            eventId = Ids.newId(),
            occurredAt = Instant.now(clock),
            clientId = clientId,
            partyId = partyId,
            tool = tool,
            capability = null,
            outcome = if (unavailable) McpToolCallFact.Outcome.UNAVAILABLE else McpToolCallFact.Outcome.DENIED,
            reason = when {
                partyId == null -> McpToolCallFact.Reason.NO_PARTY
                unavailable -> McpToolCallFact.Reason.GRANT_LOOKUP_UNAVAILABLE
                else -> McpToolCallFact.Reason.REFUSED
            },
            latencyMs = elapsedMs(startedAtNanos),
            responseBytes = 0,
            synthetic = synthetic,
        ),
    )

    /** Record a call the tool layer decided. Only the response's byte COUNT is read, never its text. */
    fun recordOutcome(
        clientId: String,
        tool: String,
        partyId: UUID,
        outcome: CustomerReadTools.Outcome,
        startedAtNanos: Long,
        synthetic: Boolean,
    ) = record(build(clientId, tool, partyId, outcome, elapsedMs(startedAtNanos), synthetic, clock))

    private fun record(fact: McpToolCallFact) {
        if (!enabled) {
            droppedDisabled.increment()
            return
        }
        @Suppress("TooGenericExceptionCaught") // Telemetry must never fail the served call; the loss is counted.
        try {
            writer.insert(fact.eventId, fact.partyId ?: fact.eventId, serialize(fact, mapper), fact.synthetic)
            written.increment()
        } catch (e: Exception) {
            droppedWrite.increment()
            log.warnf("tool-call fact not recorded (%s)", e.javaClass.simpleName)
        }
    }

    private fun elapsedMs(startedAtNanos: Long) = (System.nanoTime() - startedAtNanos).coerceAtLeast(0) / NANOS_PER_MS

    companion object {
        private val log = Logger.getLogger(McpToolCallFacts::class.java)
        private const val NANOS_PER_MS = 1_000_000L
        const val METRIC_WRITTEN = "openbank.mcp.tool_call_fact.written"
        const val METRIC_DROPPED = "openbank.mcp.tool_call_fact.dropped"

        @Suppress("LongParameterList")
        internal fun build(
            clientId: String,
            tool: String,
            partyId: UUID,
            outcome: CustomerReadTools.Outcome,
            latencyMs: Long,
            synthetic: Boolean,
            clock: Clock,
        ): McpToolCallFact {
            val decided = when (outcome) {
                is CustomerReadTools.Outcome.Allowed ->
                    Quad(McpToolCallFact.Outcome.SUCCESS, null, outcome.result.content.joinToString { it.text }, byteCount(outcome.result))
                is CustomerReadTools.Outcome.Refused -> if (outcome.unavailable) {
                    Quad(
                        McpToolCallFact.Outcome.UNAVAILABLE,
                        McpToolCallFact.Reason.REFUSED_UNAVAILABLE,
                        outcome.capability,
                        0,
                    )
                } else {
                    Quad(McpToolCallFact.Outcome.DENIED, McpToolCallFact.Reason.REFUSED, outcome.capability, 0)
                }
                is CustomerReadTools.Outcome.DownstreamRejected -> Quad(
                    McpToolCallFact.Outcome.DOWNSTREAM_REJECTED,
                    McpToolCallFact.Reason.DOWNSTREAM_REJECTED,
                    outcome.capability,
                    0,
                )
            }
            return McpToolCallFact(
                eventId = Ids.newId(),
                occurredAt = Instant.now(clock),
                clientId = clientId,
                partyId = partyId,
                tool = tool,
                capability = decided.capability,
                outcome = decided.outcome,
                reason = decided.reason,
                latencyMs = latencyMs,
                responseBytes = decided.bytes,
                synthetic = synthetic,
            )
        }

        private fun byteCount(result: ToolCallResult): Int =
            result.content.sumOf { it.text.toByteArray(Charsets.UTF_8).size }

        /**
         * The wire form: an explicit map over [McpToolCallFact.FIELDS], so no getter added to the
         * type later can reach the topic without also being added here and to the AsyncAPI schema.
         */
        internal fun serialize(fact: McpToolCallFact, mapper: ObjectMapper): String = mapper.writeValueAsString(
            linkedMapOf(
                "schemaVersion" to fact.schemaVersion,
                "eventId" to fact.eventId.toString(),
                "occurredAt" to fact.occurredAt.toString(),
                "channel" to fact.channel,
                "clientId" to fact.clientId,
                "partyId" to fact.partyId?.toString(),
                "tool" to fact.tool,
                "capability" to fact.capability,
                "outcome" to fact.outcome.name,
                "reason" to fact.reason?.name,
                "latencyMs" to fact.latencyMs,
                "responseBytes" to fact.responseBytes,
                "synthetic" to fact.synthetic,
            ).also { check(it.keys == McpToolCallFact.FIELDS) { "tool-call fact fields drifted from FIELDS" } },
        )
    }

    private data class Quad(
        val outcome: McpToolCallFact.Outcome,
        val reason: McpToolCallFact.Reason?,
        val capability: String?,
        val bytes: Int,
    )
}

/** The JDBC append. MCP resources run on worker threads, like the audit chain writer beside it. */
@ApplicationScoped
class McpToolCallFactWriter(private val dataSource: DataSource) {
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    @Suppress("MagicNumber") // JDBC positions follow the adjacent SQL.
    fun insert(eventId: UUID, aggregateId: UUID, payload: String, synthetic: Boolean) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """INSERT INTO mcp_tool_call_outbox (event_id, aggregate_id, event_type, payload, synthetic)
                   VALUES (?, ?, ?, ?, ?)""",
            ).use { insert ->
                insert.setObject(1, eventId)
                insert.setObject(2, aggregateId)
                insert.setString(3, McpToolCallFact.CE_TYPE)
                insert.setString(4, payload)
                insert.setBoolean(5, synthetic)
                insert.executeUpdate()
            }
        }
    }
}
