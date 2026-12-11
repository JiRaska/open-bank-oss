// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.productcatalog.application

import com.openbank.libs.finance.deposit.FinanceProductArithmetic
import com.openbank.libs.product.ir.ProductInterpreter
import com.openbank.libs.product.ir.ProductRevisionIr
import com.openbank.libs.product.replay.DiffOptions
import com.openbank.libs.product.replay.ProductBehaviourDiff
import com.openbank.libs.product.toolkit.RecordedPortfolio
import com.openbank.productcatalog.domain.catalog.ProductRevision
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** One backtest request, already decoded from the wire; [portfolioJson] is the recorded-history fixture text. */
data class BacktestCommand(
    val offeringId: UUID,
    val revisionId: UUID,
    val baselineRevisionId: UUID?,
    val from: LocalDate,
    val to: LocalDate,
    val materialityThreshold: BigDecimal?,
    val portfolioJson: String,
)

/**
 * The repricing backtest (ADR-0352 §11.4, phase 4): replays a recorded portfolio under the baseline
 * revision (A — by default the offering's revision published now) and under the candidate revision
 * (B — normally the draft awaiting approval) and returns the canonical `behaviour-diff.v1` tree, the
 * same bytes `obp diff --behavioural` prints for the same inputs.
 *
 * Read-only: it stores, signs and publishes nothing, and the only account data it sees is what the
 * caller sends. The replay is CPU-bound, so it runs off the event loop, after both revisions are loaded.
 */
@ApplicationScoped
class RevisionBacktestService(private val catalog: GenericCatalogService, private val clock: Clock) {

    private val diff = ProductBehaviourDiff(ProductInterpreter(FinanceProductArithmetic))

    suspend fun backtest(command: BacktestCommand): String {
        val candidate = revisionOf(command.offeringId, command.revisionId)
        val baseline = command.baselineRevisionId
            ?.let { revisionOf(command.offeringId, it) }
            ?: catalog.findPublished(command.offeringId, Instant.now(clock))
        val irA = irOf(baseline)
        val irB = irOf(candidate)
        val parsed = RecordedPortfolio.parse(command.portfolioJson, command.from, command.to, LIMITS)
        val options = command.materialityThreshold?.let(::DiffOptions) ?: DiffOptions()
        return withContext(Dispatchers.Default) {
            diff.diff(irA, irB, parsed.portfolio, parsed.range, options).canonicalJson
        }
    }

    private suspend fun revisionOf(offeringId: UUID, revisionId: UUID): ProductRevision {
        val revision = catalog.findRevision(revisionId)
        // Another offering's revision is reported exactly like a missing one: no cross-offering probe.
        if (revision.offeringId != offeringId) {
            throw CatalogNotFoundException("revision $revisionId not found")
        }
        return revision
    }

    private fun irOf(revision: ProductRevision): ProductRevisionIr = catalog.parseBehaviour(revision.content)
        ?: throw CatalogConflictException("revision ${revision.id} carries no product IR to replay")

    companion object {
        /**
         * Request budget. Same order as the agent-side diff tool: ten years of days, and a total of
         * account-days that keeps one request to seconds of CPU on one core.
         */
        val LIMITS = RecordedPortfolio.Limits(
            maxAccounts = 1_000,
            maxRangeDays = 3_660,
            maxAccountDays = 200_000,
            maxPostingsPerAccount = 1_000,
        )
    }
}
