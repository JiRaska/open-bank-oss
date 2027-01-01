// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.finrep.application.usecase

import com.openbank.finrep.application.port.inbound.FinrepUseCase
import com.openbank.finrep.application.port.inbound.GetFinrepTemplateQuery
import com.openbank.finrep.application.port.inbound.TrialBalanceEvidence
import com.openbank.finrep.application.port.out.AllowanceMovementLookup
import com.openbank.finrep.application.port.out.AllowanceMovementPort
import com.openbank.finrep.application.port.out.ExposureQualityLookup
import com.openbank.finrep.application.port.out.ExposureQualityPort
import com.openbank.finrep.application.port.out.FinrepMetricsPort
import com.openbank.finrep.application.port.out.LedgerPort
import com.openbank.finrep.application.port.out.RegulatoryFramework
import com.openbank.finrep.application.port.out.TemplateFailureReason
import com.openbank.finrep.application.port.out.TemplateRender
import com.openbank.finrep.application.port.out.TrialBalanceSnapshot
import com.openbank.finrep.domain.mapper.F0101Mapper
import com.openbank.finrep.domain.mapper.F0102Mapper
import com.openbank.finrep.domain.mapper.F0103Mapper
import com.openbank.finrep.domain.mapper.F0200Mapper
import com.openbank.finrep.domain.mapper.F1201Mapper
import com.openbank.finrep.domain.mapper.F1202Mapper
import com.openbank.finrep.domain.mapper.F1800Mapper
import com.openbank.finrep.domain.mapper.F1900Mapper
import com.openbank.finrep.domain.model.FinrepTemplate
import jakarta.enterprise.context.ApplicationScoped
import java.time.Duration
import java.time.LocalDate

/**
 * FINREP template rendering (ADR-0097 Phase 1). A pure derivation over the ledger trial balance — it
 * stores nothing and emits nothing, so **every** way it can be wrong still produces a well-formed 200
 * response. [FinrepMetricsPort] is what makes those ways visible: an empty trial balance renders a
 * template of honest-looking zeros, and a trial balance that does not satisfy double entry is
 * reported on `FinrepTemplate.isBalanced` and on the `balanced` tag of the render counter.
 *
 * That sentence used to read "is currently computed into `FinrepTemplate.isBalanced`, serialised,
 * and never looked at again". The second half stopped being true when admin-ui's export gate began
 * blocking on it (#5904); the FIRST half was never true — both mappers passed the literal `true`,
 * so the `balanced` tag had exactly one reachable value and an alert on it could not fire. Fixed in
 * #5987: the flag is now `TrialBalanceIdentity.holds(lines)`, which is falsifiable by input the
 * mappers do not otherwise read.
 */
@ApplicationScoped
class FinrepService(
    private val ledgerPort: LedgerPort,
    private val exposures: ExposureQualityPort,
    private val allowances: AllowanceMovementPort,
    private val metrics: FinrepMetricsPort,
) : FinrepUseCase {

    override suspend fun getTemplate(query: GetFinrepTemplateQuery): FinrepTemplate {
        val startedAt = System.nanoTime()
        val snapshot = trialBalance(query.templateId, query.asOf, query.evidence)
        val template = when (query.templateId) {
            "F01.01" -> F0101Mapper.map(snapshot, query.asOf)
            "F01.02" -> F0102Mapper.map(snapshot, query.asOf)
            "F01.03" -> F0103Mapper.map(snapshot, query.asOf)
            "F02.00" -> F0200Mapper.map(snapshot, query.asOf)
            "F12.01" -> allowanceTemplate(snapshot, query)
            "F12.02" -> F1202Mapper.map(snapshot, allowanceMovements(query.asOf), query.asOf)
            "F18.00" -> F1800Mapper.map(snapshot, exposureQuality(query.asOf), query.asOf)
            "F19.00" -> F1900Mapper.map(snapshot, exposureQuality(query.asOf), query.asOf)
            else -> {
                metrics.templateFailed(RegulatoryFramework.FINREP, TemplateFailureReason.UNKNOWN_TEMPLATE)
                throw IllegalArgumentException("Unknown FINREP template: ${query.templateId}")
            }
        }
        metrics.templateRendered(
            TemplateRender(
                framework = RegulatoryFramework.FINREP,
                templateId = template.templateId,
                trialBalanceLines = snapshot.lines.size,
                cells = template.cells.size,
                dataGapCells = template.dataGaps.size,
                balanced = template.isBalanced,
                balanceVerdict = template.balanceVerdict,
                duration = Duration.ofNanos(System.nanoTime() - startedAt),
            ),
        )
        return template
    }

    /** Without movements there is nothing to compare, so the ledger's year to date is not asked for. */
    private suspend fun allowanceTemplate(
        closing: TrialBalanceSnapshot,
        query: GetFinrepTemplateQuery,
    ): FinrepTemplate {
        val movements = allowanceMovements(query.asOf)
        val yearToDate = movements.result?.let { ledger { yearToDate(query.asOf, query.evidence) } }
        return F1201Mapper.map(closing, yearToDate, movements, query.asOf)
    }

    private suspend fun exposureQuality(asOf: LocalDate): ExposureQualityLookup =
        lending { exposures.exposureQualityAt(asOf) }

    /** FINREP flows run from the start of the financial year, which is the calendar year here as in F02.00. */
    private suspend fun allowanceMovements(asOf: LocalDate): AllowanceMovementLookup =
        lending { allowances.allowanceMovements(asOf.withDayOfYear(1), asOf) }

    private suspend fun trialBalance(
        templateId: String,
        asOf: LocalDate,
        evidence: TrialBalanceEvidence,
    ): TrialBalanceSnapshot = ledger {
        when {
            templateId == "F02.00" -> yearToDate(asOf, evidence)
            evidence == TrialBalanceEvidence.FROZEN -> ledgerPort.getTrialBalance(asOf)
            else -> ledgerPort.getLiveTrialBalance(asOf)
        }
    }

    private suspend fun yearToDate(asOf: LocalDate, evidence: TrialBalanceEvidence): TrialBalanceSnapshot =
        if (evidence == TrialBalanceEvidence.FROZEN) {
            ledgerPort.getYearToDateMovements(asOf)
        } else {
            ledgerPort.getLiveYearToDateMovements(asOf)
        }

    /** A disabled lending read is a data gap, a failed one is a failure. */
    private suspend fun <T> lending(read: suspend () -> T): T = counted(TemplateFailureReason.LENDING_UNAVAILABLE, read)

    private suspend fun <T> ledger(read: suspend () -> T): T = counted(TemplateFailureReason.LEDGER_UNAVAILABLE, read)

    /**
     * Count-and-rethrow: without its source no regulatory report can be produced at all, which the
     * caller must still see as a failure. The catch is deliberately broad because every REST-client
     * failure mode (connect, timeout, 5xx, deserialisation) means the same thing here.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> counted(reason: TemplateFailureReason, read: suspend () -> T): T = try {
        read()
    } catch (e: Exception) {
        metrics.templateFailed(RegulatoryFramework.FINREP, reason)
        throw e
    }
}
