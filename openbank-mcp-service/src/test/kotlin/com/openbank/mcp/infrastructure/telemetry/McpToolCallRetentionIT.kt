// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.telemetry

import com.openbank.libs.testing.containers.PostgresTestResource
import io.quarkus.test.common.QuarkusTestResource
import io.quarkus.test.common.ResourceArg
import io.quarkus.test.junit.QuarkusTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.UUID
import javax.sql.DataSource

@QuarkusTest
@QuarkusTestResource(PostgresTestResource::class, initArgs = [ResourceArg(name = "db", value = "openbank_mcp_it")])
class McpToolCallRetentionIT {
    @Inject
    lateinit var dataSource: DataSource

    @Inject
    lateinit var writer: McpToolCallFactWriter

    @Test
    fun `retention expires old undelivered facts and leaves recent rows live claims and sent rows`() {
        val party = UUID.randomUUID()
        val expired = listOf(
            FactRow("PENDING", daysOld = 8),
            FactRow("FAILED", daysOld = 8),
            FactRow("DEAD", daysOld = 8),
            FactRow("DISPATCHING", daysOld = 8, claimMinutesOld = 5),
        )
        val kept = listOf(
            FactRow("PENDING", daysOld = 1),
            FactRow("DISPATCHING", daysOld = 8),
            FactRow("SENT", daysOld = 8),
        )
        dataSource.connection.use { connection ->
            connection.prepareStatement(
                """INSERT INTO mcp_tool_call_outbox
                       (event_id, aggregate_id, event_type, payload, status, created_at, claimed_at)
                   VALUES (?, ?, 'mcp.customer.tool-call.v1', '{}', ?, now() - make_interval(days => ?),
                           now() - make_interval(mins => ?))""",
            ).use { insert ->
                (expired + kept).forEach { row ->
                    insert.setObject(1, row.id)
                    insert.setObject(2, party)
                    insert.setString(3, row.status)
                    insert.setInt(4, row.daysOld)
                    insert.setInt(5, row.claimMinutesOld)
                    insert.addBatch()
                }
                insert.executeBatch()
            }
        }

        writer.deleteExpiredUndelivered()

        val remaining = dataSource.connection.use { connection ->
            connection.prepareStatement("SELECT event_id FROM mcp_tool_call_outbox WHERE aggregate_id = ?")
                .use { select ->
                    select.setObject(1, party)
                    select.executeQuery().use { rows ->
                        buildSet { while (rows.next()) add(rows.getObject(1, UUID::class.java)) }
                    }
                }
        }
        assertThat(remaining).containsExactlyInAnyOrderElementsOf(kept.map { it.id })
    }

    private data class FactRow(val status: String, val daysOld: Int, val claimMinutesOld: Int = 0) {
        val id: UUID = UUID.randomUUID()
    }
}
