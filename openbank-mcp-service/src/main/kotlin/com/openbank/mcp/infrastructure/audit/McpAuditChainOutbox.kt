// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) OpenBank contributors. Licensed under the GNU Affero General Public License v3.0 only.
package com.openbank.mcp.infrastructure.audit

import com.openbank.libs.audit.AuditChain
import com.openbank.libs.audit.AuditChainLink
import com.openbank.libs.audit.AuditChainOutbox
import com.openbank.libs.audit.AuditOutboxRecord
import com.openbank.libs.web.SyntheticTaintContext
import io.quarkus.arc.Arc
import jakarta.enterprise.context.ApplicationScoped
import jakarta.transaction.Transactional
import java.sql.Connection
import javax.sql.DataSource

/** The MCP resources run on worker threads. A REQUIRED JDBC transaction can join a local caller. */
@ApplicationScoped
class McpAuditChainOutbox(private val writer: McpAuditChainWriter, private val taint: SyntheticTaintContext) :
    AuditChainOutbox {
    override suspend fun append(producer: String, build: (AuditChainLink?) -> AuditOutboxRecord) {
        // Only the authenticated HTTP filter establishes this request-scoped decision (ADR-0252).
        val synthetic = Arc.container().requestContext().isActive && taint.tainted
        writer.append(producer, synthetic, build)
    }
}

@ApplicationScoped
@Suppress("MagicNumber") // JDBC positions are the explicit parameter order in each adjacent SQL statement.
class McpAuditChainWriter(private val dataSource: DataSource) {
    @Transactional
    fun append(producer: String, synthetic: Boolean, build: (AuditChainLink?) -> AuditOutboxRecord) {
        dataSource.connection.use { connection ->
            val head = lockHead(connection, producer)
            val record = build(head)
            connection.prepareStatement(
                """INSERT INTO mcp_audit_outbox (event_id, aggregate_id, chain_seq, event_type, payload, synthetic)
                   VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (event_id) DO NOTHING""",
            ).use { insert ->
                insert.setObject(1, record.eventId)
                insert.setObject(2, record.aggregateId)
                insert.setLong(3, record.link.seq)
                insert.setString(4, record.eventType)
                insert.setString(5, record.payload)
                insert.setBoolean(6, synthetic)
                if (insert.executeUpdate() == 0) return
            }
            connection.prepareStatement(
                "UPDATE mcp_audit_chain_head SET seq = ?, prev_hash = ?, hash = ? WHERE producer = ?",
            ).use { update ->
                update.setLong(1, record.link.seq)
                update.setString(2, record.link.prevHash)
                update.setString(3, record.link.hash)
                update.setString(4, producer)
                check(update.executeUpdate() == 1) { "Audit chain head missing during append" }
            }
        }
    }

    private fun lockHead(connection: Connection, producer: String): AuditChainLink? {
        connection.prepareStatement(
            """INSERT INTO mcp_audit_chain_head (producer, seq, prev_hash, hash) VALUES (?, 0, ?, ?)
               ON CONFLICT (producer) DO NOTHING""",
        ).use { seed ->
            seed.setString(1, producer)
            seed.setString(2, AuditChain.GENESIS_HASH)
            seed.setString(3, AuditChain.GENESIS_HASH)
            seed.executeUpdate()
        }
        return connection.prepareStatement(
            "SELECT seq, prev_hash, hash FROM mcp_audit_chain_head WHERE producer = ? FOR UPDATE",
        ).use { lock ->
            lock.setString(1, producer)
            lock.executeQuery().use { rows ->
                check(rows.next()) { "Cannot lock audit chain head" }
                val sequence = rows.getLong("seq")
                if (sequence == 0L) {
                    null
                } else {
                    AuditChainLink(producer, sequence, rows.getString("prev_hash"), rows.getString("hash"))
                }
            }
        }
    }
}
