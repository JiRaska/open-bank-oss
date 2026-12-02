// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.analytics.infrastructure.mcp

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.analytics.application.mcp.McpToolCallRow
import com.openbank.analytics.application.port.out.ErasedSubjects
import com.openbank.analytics.application.port.out.McpToolCallSink
import com.openbank.analytics.infrastructure.clickhouse.ClickHouseClient
import io.quarkus.arc.properties.IfBuildProperty
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.inject.Inject
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Same priority as the other `sink.type=clickhouse` alternatives. */
const val CLICKHOUSE_ALTERNATIVE_PRIORITY = 100

private val CH_DT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(ZoneOffset.UTC)

/**
 * A subject id is interpolated into SQL, so it is held to a closed charset with no quote or
 * backslash — the injection boundary. Not UUID-only: erasure subjects of other categories (a consent
 * id) are tombstoned through the same table.
 */
private fun requireSubjectId(id: String): String =
    id.also { require(Regex("^[A-Za-z0-9._:-]{1,128}$").matches(it)) { "bad subject id" } }

/** `TYPE` values are code constants, but are still held to a closed charset before interpolation. */
private fun requireType(t: String): String =
    t.uppercase().also { require(Regex("^[A-Z_]{1,32}$").matches(it)) { "bad subject type" } }

/**
 * `erased_subjects` in ClickHouse (V18). Read-through, no cache: every key creation asks the table.
 * Durable, and backed up with the warehouse; the restore runbook reconciles it against
 * audit-service's ErasureDecision records (ADR-0384 D3).
 */
@ApplicationScoped
@Alternative
@Priority(CLICKHOUSE_ALTERNATIVE_PRIORITY)
@IfBuildProperty(name = "openbank.analytics.sink.type", stringValue = "clickhouse")
open class ClickHouseErasedSubjects : ErasedSubjects {
    @Inject lateinit var client: ClickHouseClient

    @Inject lateinit var mapper: ObjectMapper

    @Inject lateinit var clock: Clock

    override val durable: Boolean = true

    override suspend fun isErased(aggregateType: String, subjectId: String): Boolean {
        val sql = "SELECT count() FROM erased_subjects WHERE aggregate_type = '${requireType(aggregateType)}' " +
            "AND subject_id = '${requireSubjectId(subjectId)}' FORMAT TabSeparated"
        return client.query(sql).trim().toLong() > 0
    }

    override suspend fun record(aggregateType: String, subjectId: String) {
        val row = mapOf(
            "aggregate_type" to requireType(aggregateType),
            "subject_id" to requireSubjectId(subjectId),
            "erased_at" to CH_DT.format(Instant.now(clock)),
        )
        client.insert("erased_subjects", mapper.writeValueAsString(row))
    }
}

/** `silver_mcp_tool_calls` in ClickHouse (V18): 90-day TTL, access-log class, never bronze. */
@ApplicationScoped
@Alternative
@Priority(CLICKHOUSE_ALTERNATIVE_PRIORITY)
@IfBuildProperty(name = "openbank.analytics.sink.type", stringValue = "clickhouse")
open class ClickHouseMcpToolCallSink : McpToolCallSink {
    @Inject lateinit var client: ClickHouseClient

    @Inject lateinit var mapper: ObjectMapper

    override val durable: Boolean = true

    override suspend fun write(rows: List<McpToolCallRow>) {
        client.insert("silver_mcp_tool_calls", insertBody(rows))
    }

    /** Pure: the JSONEachRow body. Column names are the V18 table's, one object per row. */
    internal fun insertBody(rows: List<McpToolCallRow>): String =
        rows.distinctBy { it.eventId }.joinToString("\n") { r ->
            mapper.writeValueAsString(
                linkedMapOf(
                    "event_id" to r.eventId.toString(),
                    "occurred_at" to CH_DT.format(r.occurredAt),
                    "ingested_at" to CH_DT.format(r.ingestedAt),
                    "client_id" to r.clientId,
                    "party_ref" to r.partyRef,
                    "tool" to r.tool,
                    "capability" to r.capability,
                    "decision" to r.decision,
                    "outcome" to r.outcome,
                    "reject_layer" to r.rejectLayer,
                    "reject_reason" to r.rejectReason,
                    "latency_ms" to r.latencyMs,
                    "response_bytes" to r.responseBytes,
                    "page_count" to r.pageCount,
                    "window_days" to r.windowDays,
                    "synthetic" to if (r.synthetic) 1 else 0,
                    "schema_version" to r.schemaVersion,
                ),
            )
        }
}
