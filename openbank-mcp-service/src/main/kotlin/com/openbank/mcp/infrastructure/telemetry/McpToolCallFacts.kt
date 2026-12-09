// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
// A commercial licence is available from the maintainers as an alternative to the AGPL-3.0.
// See LICENSES/AGPL-3.0-only.txt or https://www.gnu.org/licenses/agpl-3.0.html for details.
package com.openbank.mcp.infrastructure.telemetry

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowLivenessRecorder
import com.openbank.mcp.application.McpToolCallFact
import com.openbank.mcp.application.protocol.ToolCallResult
import com.openbank.mcp.infrastructure.customer.CustomerReadTools
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.annotation.PostConstruct
import jakarta.enterprise.context.ApplicationScoped
import jakarta.transaction.Transactional
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import javax.sql.DataSource

/**
 * Offers one fact per admitted customer-channel tool-call decision. The request thread only
 * builds the closed fact and offers it to a bounded queue. A scheduled worker appends batches
 * to the telemetry outbox. Full queues and failed batches are dropped and counted. The separate
 * audit outbox remains the durable per-action record.
 */
@Startup
@ApplicationScoped
class McpToolCallFacts(
    private val writer: McpToolCallFactWriter,
    private val mapper: ObjectMapper,
    registry: MeterRegistry,
    private val metrics: DomainMetrics,
    @ConfigProperty(name = "openbank.mcp.tool-call-facts.enabled", defaultValue = "true")
    private val enabled: Boolean,
) {
    private val clock: Clock = Clock.systemUTC()
    private val queue = ArrayBlockingQueue<McpToolCallFact>(QUEUE_CAPACITY)
    private val written = Counter.builder(METRIC_WRITTEN).register(registry)
    private val droppedWrite = Counter.builder(METRIC_DROPPED).tag("reason", "write_failed").register(registry)
    private val droppedDisabled = Counter.builder(METRIC_DROPPED).tag("reason", "disabled").register(registry)
    private val droppedFull = Counter.builder(METRIC_DROPPED).tag("reason", "queue_full").register(registry)
    private val droppedExpired = Counter.builder(METRIC_DROPPED).tag("reason", "retention_expired").register(registry)
    private var flushLiveness: WorkflowLivenessRecorder? = null
    private var retentionLiveness: WorkflowLivenessRecorder? = null

    @PostConstruct
    fun registerLiveness() {
        if (enabled) flushLiveness = metrics.registerWorkflowLiveness(FLUSH_WORKFLOW, Duration.ofSeconds(1))
        retentionLiveness = metrics.registerWorkflowLiveness(RETENTION_WORKFLOW, Duration.ofMinutes(1))
    }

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
        } else if (!queue.offer(fact)) {
            droppedFull.increment()
        }
    }

    @Scheduled(every = "1s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP, identity = FLUSH_WORKFLOW)
    @Suppress("TooGenericExceptionCaught") // A failure loses only this bounded telemetry batch.
    fun flush() {
        if (!enabled) return
        val batch = ArrayList<McpToolCallFact>(FLUSH_BATCH)
        queue.drainTo(batch, FLUSH_BATCH)
        // best-effort: this telemetry batch does not replace the per-action audit record.
        // observed-by: openbank_mcp_tool_call_fact_dropped_total{reason="write_failed"}.
        try {
            if (batch.isNotEmpty()) {
                writer.insert(
                    batch.map { fact ->
                        McpToolCallOutboxRow(
                            eventId = fact.eventId,
                            aggregateId = fact.partyId ?: fact.eventId,
                            payload = serialize(fact, mapper),
                            synthetic = fact.synthetic,
                        )
                    },
                )
                written.increment(batch.size.toDouble())
            }
            flushLiveness?.recordSuccess()
        } catch (_: Exception) {
            droppedWrite.increment(batch.size.toDouble())
        }
    }

    @Scheduled(every = "1m", concurrentExecution = Scheduled.ConcurrentExecution.SKIP, identity = RETENTION_WORKFLOW)
    fun expireUndelivered() {
        val expired = writer.deleteExpiredUndelivered()
        if (expired > 0) droppedExpired.increment(expired.toDouble())
        retentionLiveness?.recordSuccess()
    }

    private fun elapsedMs(startedAtNanos: Long) = (System.nanoTime() - startedAtNanos).coerceAtLeast(0) / NANOS_PER_MS

    companion object {
        private const val QUEUE_CAPACITY = 2000
        private const val FLUSH_BATCH = 100
        private const val FLUSH_WORKFLOW = "mcp-tool-call-fact-flush"
        private const val RETENTION_WORKFLOW = "mcp-tool-call-fact-retention"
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
                    Quad(McpToolCallFact.Outcome.SUCCESS, null, outcome.capability, byteCount(outcome.result))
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

/** One serialized fact and its outbox routing fields. */
data class McpToolCallOutboxRow(val eventId: UUID, val aggregateId: UUID, val payload: String, val synthetic: Boolean)

/** JDBC operations used by the telemetry jobs. Neither job writes to the audit chain. */
@ApplicationScoped
class McpToolCallFactWriter(private val dataSource: DataSource) {
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    @Suppress("MagicNumber") // JDBC positions follow the adjacent SQL.
    fun insert(batch: List<McpToolCallOutboxRow>) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """INSERT INTO mcp_tool_call_outbox (event_id, aggregate_id, event_type, payload, synthetic)
                   VALUES (?, ?, ?, ?, ?)""",
            ).use { insert ->
                insert.queryTimeout = QUERY_TIMEOUT_SECONDS
                batch.forEach { row ->
                    insert.setObject(1, row.eventId)
                    insert.setObject(2, row.aggregateId)
                    insert.setString(3, McpToolCallFact.CE_TYPE)
                    insert.setString(4, row.payload)
                    insert.setBoolean(5, row.synthetic)
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }
    }

    /**
     * The fleet purges SENT rows. This separate sweep also expires terminal and undelivered facts.
     * The outer delete repeats the live-claim predicate deliberately: if a relay claims a selected
     * row while this delete waits, PostgreSQL rechecks that predicate against the claimed version.
     */
    @Transactional(Transactional.TxType.REQUIRES_NEW)
    fun deleteExpiredUndelivered(): Int = dataSource.connection.use { connection ->
        connection.prepareStatement(
            """DELETE FROM mcp_tool_call_outbox AS fact
               USING (
                   SELECT id FROM mcp_tool_call_outbox
                   WHERE status <> 'SENT' AND created_at < now() - interval '7 days'
                     AND (status <> 'DISPATCHING' OR claimed_at IS NULL OR claimed_at < now() - interval '2 minutes')
                   ORDER BY created_at, id
                   LIMIT 5000
               ) AS expired
               WHERE fact.id = expired.id
                 AND fact.status <> 'SENT' AND fact.created_at < now() - interval '7 days'
                 AND (fact.status <> 'DISPATCHING' OR fact.claimed_at IS NULL
                      OR fact.claimed_at < now() - interval '2 minutes')""",
        ).use { delete ->
            delete.queryTimeout = QUERY_TIMEOUT_SECONDS
            delete.executeUpdate()
        }
    }

    private companion object {
        const val QUERY_TIMEOUT_SECONDS = 2
    }
}
