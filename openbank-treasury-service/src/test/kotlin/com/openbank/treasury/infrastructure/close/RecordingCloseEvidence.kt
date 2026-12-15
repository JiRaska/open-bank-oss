// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.treasury.infrastructure.close

import com.openbank.libs.close.CloseJobRun
import com.openbank.treasury.application.port.out.DayJournalPostings
import com.openbank.treasury.application.port.out.InFlightRun
import com.openbank.treasury.application.port.out.TreasuryCloseEvidencePort
import io.smallrye.mutiny.Uni
import java.time.Instant
import java.time.LocalDate

/**
 * In-memory [TreasuryCloseEvidencePort] with `treasury_close_job_run`'s semantics: items accumulate
 * per (day, job), refused and its reason are the latest pass's, [markStarted] sets an in-flight marker
 * that [record] clears, and [findBetween] returns completed runs only. [postings] is the per-day
 * journal / outbox state the repository would read.
 */
class RecordingCloseEvidence : TreasuryCloseEvidencePort {
    val runs = linkedMapOf<Pair<LocalDate, String>, CloseJobRun>()
    val inFlight = linkedMapOf<Pair<LocalDate, String>, Instant>()
    val postings = mutableMapOf<LocalDate, DayJournalPostings>()

    /** When true, [markStarted] fails: the marker could not be written. */
    var markerDown = false

    private val obligations = linkedMapOf<LocalDate, Set<String>>()
    override fun requiredJobs(
        from: LocalDate,
        to: LocalDate,
        scheduled: Map<LocalDate, Set<String>>,
    ): Uni<Map<LocalDate, Set<String>>> {
        scheduled.forEach { (day, jobs) -> obligations[day] = obligations[day].orEmpty() + jobs }
        return Uni.createFrom().item(obligations.filterKeys { it in from..to })
    }

    override fun markStarted(businessDate: LocalDate, job: String, at: Instant): Uni<Unit> {
        if (markerDown) return Uni.createFrom().failure(IllegalStateException("db down"))
        inFlight[businessDate to job] = at
        started[businessDate to job] = at
        return Uni.createFrom().item(Unit)
    }

    /** `started_at` per row: it survives the pass completing, as in the table. */
    val started = linkedMapOf<Pair<LocalDate, String>, Instant>()

    override fun latestCompletedPassStart(job: String, from: LocalDate): Uni<Instant?> = Uni.createFrom().item(
        started.filter { (key, _) ->
            key.second == job && !key.first.isBefore(from) && key !in inFlight && runs[key]?.refused == 0
        }.values.maxOrNull(),
    )

    /** When true, [record] fails and the in-flight marker remains. */
    var recordDown = false

    /** Optional failure returned by [record], selected from the attempted run. */
    var recordFailure: (CloseJobRun) -> Throwable? = { null }

    var findBetweenFailure: Throwable? = null
    var inFlightBetweenFailure: Throwable? = null

    override fun record(run: CloseJobRun): Uni<Unit> {
        if (recordDown) return Uni.createFrom().failure(IllegalStateException("evidence store down"))
        recordFailure(run)?.let { return Uni.createFrom().failure(it) }
        val key = run.businessDate to run.job
        val prior = runs[key]
        runs[key] = if (prior == null) run else run.copy(itemsProcessed = prior.itemsProcessed + run.itemsProcessed)
        inFlight.remove(key)
        return Uni.createFrom().item(Unit)
    }

    override fun findBetween(from: LocalDate, to: LocalDate): Uni<List<CloseJobRun>> {
        findBetweenFailure?.let { return Uni.createFrom().failure(it) }
        return Uni.createFrom().item(
            runs.filter { (key, run) -> run.businessDate in from..to && key !in inFlight }.values.toList(),
        )
    }

    override fun inFlightBetween(from: LocalDate, to: LocalDate): Uni<List<InFlightRun>> {
        inFlightBetweenFailure?.let { return Uni.createFrom().failure(it) }
        return Uni.createFrom().item(
            inFlight.filter { (key, _) ->
                key.first in from..to
            }.map { (key, at) -> InFlightRun(key.first, key.second, at) },
        )
    }

    override fun postingsFor(accountingDate: LocalDate): Uni<DayJournalPostings> =
        Uni.createFrom().item(postings[accountingDate] ?: DayJournalPostings(0, 0, 0))
}
