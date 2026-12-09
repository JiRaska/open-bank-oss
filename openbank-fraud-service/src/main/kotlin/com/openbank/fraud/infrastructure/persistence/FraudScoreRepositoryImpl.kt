// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.fraud.infrastructure.persistence

import com.fasterxml.jackson.databind.ObjectMapper
import com.openbank.fraud.application.port.out.FraudScoreRepository
import com.openbank.fraud.application.port.out.McpProposalCounts
import com.openbank.fraud.application.port.out.McpShadowSummary
import com.openbank.fraud.application.port.out.ScoredRecord
import com.openbank.fraud.domain.model.FraudScore
import com.openbank.fraud.domain.model.ScoreRequest
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.hibernate.reactive.panache.Panache
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheEntity
import io.quarkus.hibernate.reactive.panache.kotlin.PanacheRepository
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.mutiny.pgclient.PgPool
import io.vertx.mutiny.sqlclient.Tuple
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Table
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@Entity
@Table(name = "fraud_scores")
class FraudScoreEntity : PanacheEntity() {
    @Column(name = "score_id", nullable = false, unique = true)
    lateinit var scoreId: UUID

    @Column(name = "amount", nullable = false)
    lateinit var amount: BigDecimal

    @Column(name = "currency", nullable = false)
    lateinit var currency: String

    @Column(name = "rail", nullable = false)
    lateinit var rail: String

    @Column(name = "account_id")
    var accountId: UUID? = null

    @Column(name = "counterparty_id")
    var counterpartyId: UUID? = null

    @Column(name = "verdict", nullable = false)
    lateinit var verdict: String

    @Column(name = "score", nullable = false)
    var score: Int = 0

    @Column(name = "reasons_json", columnDefinition = "TEXT")
    lateinit var reasonsJson: String

    @Column(name = "rule_version", nullable = false)
    lateinit var ruleVersion: String

    /** ADR-0347: the threshold-set version this verdict was evaluated against; null = none active. */
    @Column(name = "threshold_set_version")
    var thresholdSetVersion: Int? = null

    @Column(name = "created_at", nullable = false)
    lateinit var createdAt: Instant

    @Column(name = "origin")
    var origin: String? = null

    @Column(name = "origin_client_id")
    var originClientId: String? = null

    @Column(name = "proposal_age_seconds")
    var proposalAgeSeconds: Long? = null

    @Column(name = "synthetic", nullable = false)
    var synthetic: Boolean = false

    @Column(name = "mcp_new_payee")
    var mcpNewPayee: Boolean? = null

    @Column(name = "mcp_shadow_verdict")
    var mcpShadowVerdict: String? = null

    @Column(name = "mcp_shadow_score")
    var mcpShadowScore: Int? = null

    @Column(name = "mcp_shadow_reasons_json", columnDefinition = "TEXT")
    var mcpShadowReasonsJson: String? = null

    @Column(name = "mcp_shadow_model_version")
    var mcpShadowModelVersion: String? = null
}

/**
 * Reactive Panache persistence adapter (ADR-0009 Postgres-per-service). Each scoring decision is
 * written as an immutable audit row — the reference fraud-rate dataset (RTS Art. 18) and the
 * per-verdict evidence trail.
 */
@ApplicationScoped
class FraudScoreRepositoryImpl(private val clock: Clock, private val pool: PgPool) :
    FraudScoreRepository,
    PanacheRepository<FraudScoreEntity> {

    @Inject lateinit var objectMapper: ObjectMapper

    override suspend fun save(request: ScoreRequest, result: FraudScore): UUID {
        val entity = toEntity(request, result, objectMapper, clock)
        Panache.withTransaction { persist(entity) }.awaitSuspending()
        return entity.scoreId
    }

    override suspend fun findRecentByVerdict(verdict: String, limit: Int): List<ScoredRecord> = Panache.withSession {
        find("verdict = ?1 ORDER BY createdAt DESC", verdict).page(0, limit.coerceIn(1, MAX_QUEUE_LIMIT)).list()
    }.awaitSuspending().map { it.toScoredRecord() }

    override suspend fun countRecentByAccountAndVerdict(accountId: UUID, verdict: String, since: Instant): Long =
        Panache.withSession {
            count("accountId = ?1 and verdict = ?2 and createdAt >= ?3", accountId, verdict, since)
        }.awaitSuspending()

    override suspend fun countMcpProposals(accountId: UUID, since: Instant): McpProposalCounts {
        val row = pool.preparedQuery(COUNT_MCP_SQL)
            .execute(Tuple.of(accountId, since.atOffset(ZoneOffset.UTC)))
            .awaitSuspending().first()
        return McpProposalCounts(row.getLong(0), row.getLong(1))
    }

    override suspend fun mcpShadowSummary(since: Instant): McpShadowSummary {
        val rows = pool.preparedQuery(SUMMARY_SQL)
            .execute(Tuple.of(since.atOffset(ZoneOffset.UTC)))
            .awaitSuspending()
        val grouped = rows.groupingBy { it.getString(0) }.fold(
            { _, _ -> mutableMapOf<String, Long>() },
        ) { _, values, row ->
            values[row.getString(1)] = row.getLong(2)
            values
        }
        val verdicts = grouped["verdict"].orEmpty()
        return McpShadowSummary(
            since = since,
            total = verdicts.values.sum(),
            byVerdict = verdicts,
            byReason = grouped["reason"].orEmpty(),
            byModelVersion = grouped["model"].orEmpty(),
        )
    }

    private companion object {
        const val MAX_QUEUE_LIMIT = 200
        const val COUNT_MCP_SQL = """
            select count(*), count(*) filter (where mcp_new_payee = true)
            from fraud_scores
            where account_id = $1 and origin = 'MCP_CLIENT_PROPOSAL' and synthetic = false
              and created_at >= $2
        """
        const val SUMMARY_SQL = """
            select 'verdict', mcp_shadow_verdict, count(*) from fraud_scores
            where origin = 'MCP_CLIENT_PROPOSAL' and synthetic = false and created_at >= $1
              and mcp_shadow_verdict is not null
            group by mcp_shadow_verdict
            union all
            select 'reason', reason, count(*) from fraud_scores,
              lateral jsonb_array_elements_text(mcp_shadow_reasons_json::jsonb) reason
            where origin = 'MCP_CLIENT_PROPOSAL' and synthetic = false and created_at >= $1
            group by reason
            union all
            select 'model', mcp_shadow_model_version, count(*) from fraud_scores
            where origin = 'MCP_CLIENT_PROPOSAL' and synthetic = false and created_at >= $1
              and mcp_shadow_model_version is not null
            group by mcp_shadow_model_version
        """
    }
}

// Mapper kept at file scope (pure function over an injected ObjectMapper) so the repository class
// stays within detekt's per-class function budget — mirrors the kyc/audit pattern.
private fun toEntity(request: ScoreRequest, result: FraudScore, objectMapper: ObjectMapper, clock: Clock) =
    FraudScoreEntity().also {
        it.scoreId = Ids.newId()
        it.amount = request.amount
        it.currency = request.currency
        it.rail = request.rail
        it.accountId = request.accountId
        it.counterpartyId = request.counterpartyId
        it.verdict = result.verdict.name
        it.score = result.score
        it.reasonsJson = objectMapper.writeValueAsString(result.reasons)
        it.ruleVersion = result.ruleVersion
        it.thresholdSetVersion = result.thresholdSetVersion
        it.createdAt = Instant.now(clock)
        it.origin = request.evidence.origin?.name
        it.originClientId = request.evidence.originClientId
        it.proposalAgeSeconds = request.evidence.proposalAgeSeconds
        it.synthetic = request.synthetic
        it.mcpNewPayee = request.payeeKey?.let { request.isNewPayee }
        it.mcpShadowVerdict = result.mcpShadow?.verdict?.name
        it.mcpShadowScore = result.mcpShadow?.score
        it.mcpShadowReasonsJson = result.mcpShadow?.let { shadow ->
            objectMapper.writeValueAsString(shadow.reasons.map { reason -> reason.name })
        }
        it.mcpShadowModelVersion = result.mcpShadow?.modelVersion
    }

private fun FraudScoreEntity.toScoredRecord() = ScoredRecord(
    scoreId = scoreId,
    amount = amount,
    currency = currency,
    rail = rail,
    accountId = accountId,
    counterpartyId = counterpartyId,
    verdict = verdict,
    score = score,
    ruleVersion = ruleVersion,
    createdAt = createdAt,
)
