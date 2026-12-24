// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.tax.application.usecase

import com.openbank.libs.domain.calendar.AccountingClock
import com.openbank.tax.application.port.out.ReturnCatalogueSource
import com.openbank.tax.application.port.out.ReturnDataPort
import com.openbank.tax.application.port.out.ReturnDataUnavailableException
import com.openbank.tax.application.port.out.StatutoryReturnHistoryRepository
import com.openbank.tax.application.port.out.StatutoryReturnRepository
import com.openbank.tax.domain.model.TaxConflictException
import com.openbank.tax.domain.model.TaxValidationException
import com.openbank.tax.domain.returns.Periodicity
import com.openbank.tax.domain.returns.ReportingPeriod
import com.openbank.tax.domain.returns.ReturnCatalogue
import com.openbank.tax.domain.returns.ReturnDefinition
import com.openbank.tax.domain.returns.ReturnScope
import com.openbank.tax.domain.returns.StatutoryReturn
import jakarta.enterprise.context.ApplicationScoped
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** Which entities report: the company itself, plus the funds it manages. */
data class ReportingEntities(
    val companyId: String,
    val fundIds: List<String>,
    val reportingStart: LocalDate?,
    /**
     * A catalogue's own first reporting day where it differs from [reportingStart]. A working-day
     * feed (CEÚ) MUST have one: the pension start would demand a CEÚ overview for every working
     * day since then, and an absent one means the feed is not live yet, not overdue.
     */
    val catalogueStarts: Map<String, LocalDate> = emptyMap(),
    /**
     * Catalogues whose COMPANY returns are read from the company's own books, with the day those
     * books open. A period that ended earlier has no books and can never be assembled, so it is
     * not an obligation. Fund returns do not come from these books and are not affected.
     */
    val companyBooksOpened: Map<String, LocalDate> = emptyMap(),
) {
    fun startFor(catalogue: ReturnCatalogue): LocalDate? = catalogueStarts[catalogue.id]
        ?: reportingStart.takeUnless { isWorkingDayFeed(catalogue) }

    /** The first day [scope] owes anything under [catalogue], or null when that is not declared. */
    fun startFor(catalogue: ReturnCatalogue, scope: ReturnScope): LocalDate? {
        val start = startFor(catalogue) ?: return null
        val opened = companyBooksOpened[catalogue.id]?.takeIf { scope == ReturnScope.COMPANY } ?: return start
        return maxOf(start, opened)
    }

    /**
     * Why it cannot be said whether a return of [scope] was never started, or null when it can.
     * A working-day feed without its own start is not live yet, so nothing about it is unknown.
     */
    fun uncheckedReason(catalogue: ReturnCatalogue, scope: ReturnScope): UncheckedReason? = when {
        startFor(catalogue) == null ->
            UncheckedReason.REPORTING_START_NOT_DECLARED.takeUnless { isWorkingDayFeed(catalogue) }
        forScope(scope).isEmpty() -> UncheckedReason.FUND_ROSTER_NOT_DECLARED
        else -> null
    }

    private fun isWorkingDayFeed(catalogue: ReturnCatalogue) =
        catalogue.returns.any { it.periodicity == Periodicity.WORKING_DAY }

    fun forScope(scope: ReturnScope): List<String> = when (scope) {
        ReturnScope.COMPANY -> listOf(companyId)
        ReturnScope.FUND -> fundIds
    }

    /**
     * What an operator has not yet declared, or null when the deadline check can run. A deployment
     * without these is unconfigured on purpose, not broken: callers report the two states apart.
     */
    fun missingConfiguration(catalogues: List<ReturnCatalogue>): String? = when {
        reportingStart == null -> "Statutory return reporting start is not configured"
        fundIds.isEmpty() && catalogues.any { catalogue -> catalogue.returns.any { it.scope == ReturnScope.FUND } } ->
            "Statutory return fund roster is not configured"
        else -> null
    }
}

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

class StatutoryReturnNotFoundException(message: String) : RuntimeException(message)

/**
 * Pension (and any catalogue-defined) statutory returns on the ADR-0180 filing lifecycle (ADR-0336).
 *
 * The service deliberately does not decide WHAT a return contains — the catalogue does — only
 * that a return is assembled from sourced figures after its period ends, approved by a second
 * person, submitted exactly as attested, and visible the moment its deadline passes.
 */
@ApplicationScoped
class StatutoryReturnService(
    private val catalogues: ReturnCatalogueSource,
    private val data: ReturnDataPort,
    private val repository: StatutoryReturnRepository,
    private val history: StatutoryReturnHistoryRepository,
    private val entities: ReportingEntities,
    private val accountingClock: AccountingClock,
    private val clock: Clock,
) {
    fun catalogues(): List<ReturnCatalogue> = catalogues.catalogues()

    suspend fun assemble(
        catalogueId: String,
        returnCode: String,
        entityId: String,
        periodLabel: String,
        by: String,
    ): StatutoryReturn {
        val (catalogue, definition) = catalogues.resolve(catalogueId, returnCode)
        val period = ReportingPeriod.parse(definition.periodicity, periodLabel)
        requireDeclaredEntity(entities, definition, entityId)
        requirePeriodEnded(definition, period, accountingClock.today())
        val latest = repository.latestRevision(catalogue.id, definition.code, entityId, period)
        requireNoOpenRevision(latest, definition, period, entityId)
        val assembly = data.fetch(catalogue, definition, entityId, period)
        val assembled = StatutoryReturn.assemble(
            catalogue = catalogue,
            definition = definition,
            entityId = entityId,
            period = period,
            revision = (latest?.revision ?: 0) + 1,
            values = assembly.values,
            lines = assembly.lines,
            by = by,
            at = Instant.now(clock),
        )
        val stored = repository.insert(assembled)
        assembly.onStored?.invoke(stored)
        return stored
    }

    suspend fun approve(id: UUID, by: String): StatutoryReturn {
        val current = get(id)
        return repository.save(current.approve(by, Instant.now(clock)), expectedVersion = current.version)
    }

    suspend fun submit(id: UUID, reference: String, by: String): StatutoryReturn {
        val current = get(id)
        return repository.save(current.submit(reference, by, Instant.now(clock)), expectedVersion = current.version)
    }

    /** Record the regulator's acknowledgement (accepted) or rejection of a SUBMITTED revision. */
    suspend fun acknowledge(id: UUID, accepted: Boolean, detail: String, by: String): StatutoryReturn {
        val current = get(id)
        val answered = current.acknowledge(accepted, detail, by, Instant.now(clock))
        // An identical repeat returns the stored state unchanged; nothing to save.
        if (answered === current) return current
        return repository.save(answered, expectedVersion = current.version)
    }

    suspend fun get(id: UUID): StatutoryReturn =
        repository.findReturn(id) ?: throw StatutoryReturnNotFoundException("No statutory return $id")

    /**
     * Every return whose statutory deadline has passed without a SUBMITTED revision.
     *
     * Counts returns that were never assembled, not only stored ones left unsubmitted: the silent
     * failure in periodic reporting is the return nobody started, and a register of stored rows
     * cannot see it. A missing reporting start or fund roster makes the expected obligations
     * unknowable, so the check fails instead of publishing a misleading zero.
     */
    suspend fun breaches(): List<ReturnBreach> {
        entities.missingConfiguration(catalogues.catalogues())?.let {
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
                val start = entities.startFor(catalogue, definition.scope) ?: return@flatMap emptyList()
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

private fun ReturnCatalogueSource.resolve(
    catalogueId: String,
    returnCode: String,
): Pair<ReturnCatalogue, ReturnDefinition> {
    val catalogue = catalogues().firstOrNull { it.id == catalogueId }
        ?: throw StatutoryReturnNotFoundException("No return catalogue '$catalogueId'")
    val definition = catalogue.definition(returnCode)
        ?: throw StatutoryReturnNotFoundException("Catalogue '$catalogueId' has no return '$returnCode'")
    return catalogue to definition
}

private fun requireDeclaredEntity(entities: ReportingEntities, definition: ReturnDefinition, entityId: String) {
    if (entityId !in entities.forScope(definition.scope)) {
        throw TaxValidationException(
            "$entityId is not a declared ${definition.scope} reporting entity for ${definition.code}",
        )
    }
}

private fun requirePeriodEnded(definition: ReturnDefinition, period: ReportingPeriod, today: LocalDate) {
    if (!period.endDate.isBefore(today)) {
        throw TaxConflictException(
            "${definition.code} ${period.label} has not ended (accounting day is $today) — cannot assemble a partial period",
        )
    }
}

/**
 * Figures are never re-totalled underneath an approval; a correction follows a revision the
 * regulator holds or refused (SUBMITTED, ACKNOWLEDGED, REJECTED).
 */
private fun requireNoOpenRevision(
    latest: StatutoryReturn?,
    definition: ReturnDefinition,
    period: ReportingPeriod,
    entityId: String,
) {
    if (latest != null && !latest.status.closed) {
        throw TaxConflictException(
            "${definition.code} ${period.label} for $entityId already has revision ${latest.revision} " +
                "in ${latest.status} — finish or correct that one",
        )
    }
}
