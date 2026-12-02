// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.persistence

import com.openbank.fraud.application.port.out.McpShadowSummary
import com.openbank.fraud.application.port.out.McpShadowVerdictRepository
import com.openbank.fraud.application.port.out.PartyProposalCounts
import com.openbank.fraud.application.port.out.RecordedMcpShadowVerdict
import com.openbank.fraud.domain.mcp.AmountBand
import com.openbank.fraud.domain.mcp.McpRiskReason
import com.openbank.fraud.domain.mcp.McpShadowAssessment
import com.openbank.libs.fincrime.FraudVerdict
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Row
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Reactive SQL adapter for `mcp_proposal_shadow_verdict` (V14). Insert-only; the table rejects UPDATE/DELETE. */
@ApplicationScoped
class McpShadowVerdictRepositoryImpl(private val pool: PgPool) : McpShadowVerdictRepository {

    override suspend fun find(proposalId: UUID): RecordedMcpShadowVerdict? =
        pool.preparedQuery(SELECT_SQL).execute(Tuple.of(proposalId.toString())).awaitSuspending()
            .firstOrNull()?.toRecord()

    override suspend fun insertIfAbsent(record: RecordedMcpShadowVerdict): RecordedMcpShadowVerdict {
        val a = record.assessment
        val params = Tuple.tuple()
            .addString(record.proposalId.toString())
            .addString(record.partyId.toString())
            .addString(record.mcpClientId)
            .addString(a.verdict.name)
            .addInteger(a.score)
            .addString(a.reasons.map { it.name }.sorted().joinToString(","))
            .addString(a.amountBand.name)
            .addValue(record.newPayee)
            .addString(a.modelVersion)
            .addBoolean(record.synthetic)
            .addOffsetDateTime(record.assessedAt.atOffset(ZoneOffset.UTC))
        pool.preparedQuery(INSERT_SQL).execute(params).awaitSuspending()
        // ON CONFLICT DO NOTHING: whichever row exists now is the decision of record.
        return checkNotNull(find(record.proposalId)) { "shadow verdict row missing after insert" }
    }

    override suspend fun countForParty(partyId: UUID, since: Instant, excludeProposalId: UUID): PartyProposalCounts {
        val row = pool.preparedQuery(COUNT_SQL).execute(
            Tuple.of(partyId.toString(), since.atOffset(ZoneOffset.UTC), excludeProposalId.toString()),
        ).awaitSuspending().first()
        return PartyProposalCounts(total = row.getLong(0), newPayee = row.getLong(1))
    }

    override suspend fun summarySince(since: Instant): McpShadowSummary {
        val rows = pool.preparedQuery(SUMMARY_SQL).execute(Tuple.of(since.atOffset(ZoneOffset.UTC)))
            .awaitSuspending().toList()
        val byVerdict = sortedMapOf<String, Long>()
        val byReason = sortedMapOf<String, Long>()
        val byModel = sortedMapOf<String, Long>()
        var total = 0L
        rows.forEach { r ->
            val n = r.getLong("n")
            total += n
            byVerdict.merge(r.getString("verdict"), n, Long::plus)
            byModel.merge(r.getString("model_version"), n, Long::plus)
            r.getString("reasons").split(',').filter { it.isNotBlank() }.forEach { byReason.merge(it, n, Long::plus) }
        }
        return McpShadowSummary(since, total, byVerdict, byReason, byModel)
    }

    private fun Row.toRecord() = RecordedMcpShadowVerdict(
        proposalId = getUUID("proposal_id"),
        partyId = getUUID("party_id"),
        mcpClientId = getString("mcp_client_id"),
        assessment = McpShadowAssessment(
            verdict = FraudVerdict.valueOf(getString("verdict")),
            score = getInteger("score"),
            reasons = getString("reasons").split(',').filter { it.isNotBlank() }
                .mapNotNull { name -> McpRiskReason.entries.firstOrNull { it.name == name } }.toSet(),
            amountBand = AmountBand.valueOf(getString("amount_band")),
            modelVersion = getString("model_version"),
        ),
        newPayee = getBoolean("new_payee"),
        synthetic = getBoolean("synthetic"),
        assessedAt = getOffsetDateTime("assessed_at").toInstant(),
    )

    private companion object {
        const val COLUMNS =
            "proposal_id, party_id, mcp_client_id, verdict, score, reasons, amount_band, new_payee, " +
                "model_version, synthetic, assessed_at"
        const val SELECT_SQL = "SELECT $COLUMNS FROM mcp_proposal_shadow_verdict WHERE proposal_id = $1::uuid"
        const val INSERT_SQL =
            "INSERT INTO mcp_proposal_shadow_verdict ($COLUMNS) " +
                "VALUES ($1::uuid, $2::uuid, $3, $4, $5, $6, $7, $8, $9, $10, $11) " +
                "ON CONFLICT (proposal_id) DO NOTHING"
        const val COUNT_SQL =
            "SELECT count(*), count(*) FILTER (WHERE new_payee) FROM mcp_proposal_shadow_verdict " +
                "WHERE party_id = $1::uuid AND assessed_at >= $2 AND proposal_id <> $3::uuid"

        // Synthetic traffic is scored but excluded from the baseline the panel reads (ADR-0252).
        const val SUMMARY_SQL =
            "SELECT verdict, model_version, reasons, count(*) AS n FROM mcp_proposal_shadow_verdict " +
                "WHERE assessed_at >= $1 AND NOT synthetic GROUP BY verdict, model_version, reasons"
    }
}
