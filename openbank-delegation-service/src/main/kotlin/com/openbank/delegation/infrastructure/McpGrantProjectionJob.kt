// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.infrastructure

import com.openbank.libs.observability.DomainMetrics
import com.openbank.libs.observability.WorkflowOutcome
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.sqlclient.Pool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.time.Duration
import java.util.Optional

/** ADR-0384 D1: both DPoP and hosted connections commit one delegation grant per selected account. */
@Startup
@ApplicationScoped
class McpGrantProjectionJob(
    private val pool: Pool,
    registry: MeterRegistry,
    domainMetrics: DomainMetrics,
    @ConfigProperty(name = "openbank.delegation.mcp-metric-clients") configuredClients: Optional<List<String>>,
) {
    private val clients = configuredClients.orElse(emptyList()).toSet()
    private val liveness = domainMetrics.registerWorkflowLiveness(WORKFLOW, Duration.ofMinutes(1))

    @Volatile
    private var snapshot: Snapshot? = null

    init {
        require(clients.size <= MAX_CLIENTS && clients.all { SHORT_ID.matches(it) && it != UNLISTED }) {
            "MCP projection labels must be distinct from the unlisted bucket and use at most 25 registered short IDs"
        }
        for (client in clients + UNLISTED) {
            Gauge.builder("openbank.delegation.mcp.active.grants", this) { job ->
                job.snapshot?.let { (it.grants[client] ?: 0L).toDouble() } ?: Double.NaN
            }.tag("client", client).register(registry)
        }
        Gauge.builder("openbank.delegation.mcp.connected.clients", this) { job ->
            job.snapshot?.clients?.toDouble() ?: Double.NaN
        }.register(registry)
        // ADR-0384 D4: OPEN break-glass reviews past their 24h due time. No labels: drives one alert.
        Gauge.builder("openbank.delegation.breakglass.review.overdue", this) { job ->
            job.snapshot?.overdueReviews?.toDouble() ?: Double.NaN
        }.register(registry)
    }

    @Scheduled(every = "1m", identity = WORKFLOW, concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    suspend fun refresh() {
        @Suppress("TooGenericExceptionCaught") // Record incomplete projections and preserve the scheduler failure.
        val next = try {
            readSnapshot()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            liveness.recordRun(WorkflowOutcome.Failed)
            throw failure
        }
        snapshot = next
        // The workflow unit is one published snapshot, even when the measured counts are zero.
        liveness.recordRun(succeeded = 1)
    }

    private suspend fun readSnapshot(): Snapshot {
        val parameters = Tuple.tuple().addArrayOfString(clients.toTypedArray())
        val rows = pool.preparedQuery(COUNT_ACTIVE).execute(parameters).awaitSuspending()
        val grants = mutableMapOf<String, Long>()
        var connectedClients = 0L
        for (row in rows) {
            grants[row.getString("client_label")] = row.getLong("grants")
            connectedClients += row.getLong("clients")
        }
        val overdue = pool.query(COUNT_OVERDUE_REVIEWS).execute().awaitSuspending().first().getLong(0)
        return Snapshot(grants, connectedClients, overdue)
    }

    private data class Snapshot(val grants: Map<String, Long>, val clients: Long, val overdueReviews: Long)

    private companion object {
        const val WORKFLOW = "mcp-grant-projection"
        const val MAX_CLIENTS = 25
        const val UNLISTED = "unlisted"
        val SHORT_ID = Regex("[a-z0-9-]{1,32}")
        const val COUNT_OVERDUE_REVIEWS =
            "SELECT count(*) FROM mcp_breakglass_reviews WHERE state = 'OPEN' AND due_at <= statement_timestamp()"

        // Do the bucketing in Postgres: even an unknown client ID never leaves the database.
        val COUNT_ACTIVE = """
            SELECT CASE WHEN g.grantee_client_id = ANY ($1::text[]) THEN g.grantee_client_id
                        ELSE 'unlisted' END AS client_label,
                   count(*) AS grants, count(DISTINCT g.grantee_client_id) AS clients
            FROM delegation_grants g
            LEFT JOIN mcp_connect_requests c ON c.connection_id = g.mcp_connection_id
            WHERE g.grantee_type = 'MCP_CLIENT' AND g.status = 'ACTIVE'
              AND g.valid_from <= statement_timestamp()
              AND (g.valid_to IS NULL OR g.valid_to > statement_timestamp())
              AND (g.mcp_connection_id IS NULL OR (
                  c.party_id = g.grantor_party_id AND c.client_id = g.grantee_client_id
                  AND c.revoked_at IS NULL AND c.activated_at <= statement_timestamp()
                  AND c.grant_valid_until > statement_timestamp()
                  AND (c.hosted_refresh_last_used_at IS NULL
                       OR c.hosted_refresh_last_used_at > statement_timestamp() - interval '720 hours')
              ))
            GROUP BY client_label
        """.trimIndent()
    }
}
