// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.application.usecase

import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.tax.application.port.out.ReturnCatalogueSource
import com.openbank.tax.application.port.out.ReturnDataUnavailableException
import com.openbank.tax.application.port.out.StatutoryReturnHistoryRepository
import com.openbank.tax.domain.returns.ReportingPeriod
import com.openbank.tax.domain.returns.ReturnDefinition
import jakarta.enterprise.context.ApplicationScoped
import java.time.LocalDate

enum class BreachKind { NOT_ASSEMBLED, NOT_SUBMITTED }

data class ReturnBreach(
    val catalogueId: String,
    val returnCode: String,
    val entityId: String,
    val period: String,
    val dueDate: LocalDate,
    val kind: BreachKind,
)

enum class UncheckedReason { REPORTING_START_NOT_DECLARED, FUND_ROSTER_NOT_DECLARED }

/** A periodic return for which nobody can say whether a period was never started. */
data class UncheckedReturn(val catalogueId: String, val returnCode: String, val reason: UncheckedReason)

/**
 * What the deadline check established, and what it could not. [breaches] is the whole truth only
 * while [unchecked] is empty; an empty [breaches] next to a non-empty [unchecked] is not "none".
 */
data class DeadlineStatus(val breaches: List<ReturnBreach>, val unchecked: List<UncheckedReturn>)

/**
 * The deadline check over the statutory returns (ADR-0336): which obligations are past due, and
 * which cannot be judged with the declared configuration. Read-only and headers only.
 */
@ApplicationScoped
class StatutoryDeadlineService(
    private val catalogues: ReturnCatalogueSource,
    private val history: StatutoryReturnHistoryRepository,
    private val entities: ReportingEntities,
    private val accountingClock: AccountingClock,
) {
    /** The first input an operator has not declared, or null when [breaches] can answer. */
    fun missingConfiguration(): String? = entities.missingConfiguration(catalogues.catalogues())

    /**
     * Every return whose statutory deadline has passed without a SUBMITTED revision.
     *
     * Counts returns that were never assembled, not only stored ones left unsubmitted: the silent
     * failure in periodic reporting is the return nobody started, and a register of stored rows
     * cannot see it. A missing reporting start or fund roster makes the expected obligations
     * unknowable, so the check fails instead of publishing a misleading zero.
     */
    suspend fun breaches(): List<ReturnBreach> {
        missingConfiguration()?.let {
            throw ReturnDataUnavailableException("$it; deadline status is unavailable")
        }
        return knownBreaches()
    }

    /**
     * The deadline check as far as the declared configuration reaches, naming every return it could
     * not judge. One undeclared input (the fund roster) must not hide a missed company deadline,
     * and must not read as "nothing is overdue" either.
     */
    suspend fun deadlineStatus(): DeadlineStatus = DeadlineStatus(
        breaches = knownBreaches(),
        unchecked = catalogues.catalogues().flatMap { catalogue ->
            catalogue.returns.filter { it.filingObligation && !it.onDemand }.mapNotNull { definition ->
                entities.uncheckedReason(catalogue, definition.scope)
                    ?.let { UncheckedReturn(catalogue.id, definition.code, it) }
            }
        },
    )

    private suspend fun knownBreaches(): List<ReturnBreach> {
        val today = accountingClock.today()
        val obligations = catalogues.catalogues()
            .flatMap { c -> c.returns.filter { it.filingObligation }.map { c.id to it.code } }.toSet()
        val stored = history.allHeaders().filter { (it.catalogueId to it.returnCode) in obligations }
        val latestByKey = stored.groupBy { Key(it.catalogueId, it.returnCode, it.entityId, it.period) }
            .mapValues { (_, revisions) -> revisions.maxBy { it.revision } }
        val breaches = mutableListOf<ReturnBreach>()
        latestByKey.forEach { (key, latest) ->
            if (latest.isOverdueAt(today)) {
                breaches +=
                    ReturnBreach(
                        key.catalogueId,
                        key.returnCode,
                        key.entityId,
                        key.period.label,
                        latest.dueDate,
                        BreachKind.NOT_SUBMITTED,
                    )
            }
        }
        return breaches + notAssembled(today, latestByKey.keys)
    }

    private fun notAssembled(today: LocalDate, existing: Set<Key>): List<ReturnBreach> =
        catalogues.catalogues().flatMap { catalogue ->
            catalogue.returns.filter { it.filingObligation && !it.onDemand }.flatMap { definition ->
                // A working-day feed with no start of its own is not live yet: nothing is overdue.
                val start = entities.startFor(catalogue, definition) ?: return@flatMap emptyList()
                expectedPeriods(definition, start, today).flatMap { period ->
                    entities.forScope(definition.scope)
                        .filter { entityId -> Key(catalogue.id, definition.code, entityId, period) !in existing }
                        .map { entityId ->
                            ReturnBreach(
                                catalogue.id,
                                definition.code,
                                entityId,
                                period.label,
                                definition.dueDate(period),
                                BreachKind.NOT_ASSEMBLED,
                            )
                        }
                }
            }
        }

    /** Periods ending on/after [start] whose due date is already behind [today]. */
    private fun expectedPeriods(
        definition: ReturnDefinition,
        start: LocalDate,
        today: LocalDate,
    ): List<ReportingPeriod> {
        val periods = mutableListOf<ReportingPeriod>()
        var period = ReportingPeriod.lastEndedBefore(definition.periodicity, today)
        while (!period.endDate.isBefore(start)) {
            if (today.isAfter(definition.dueDate(period))) periods += period
            period = period.previous()
        }
        return periods
    }

    private data class Key(
        val catalogueId: String,
        val returnCode: String,
        val entityId: String,
        val period: ReportingPeriod,
    )
}
