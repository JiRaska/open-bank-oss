// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.application.usecase

import com.openbank.libs.observability.DomainMetrics
import com.openbank.sanctions.application.port.out.ListImportOutcome
import com.openbank.sanctions.application.port.out.ListImportResult
import com.openbank.sanctions.application.port.out.SanctionsChangePublisher
import com.openbank.sanctions.application.port.out.SanctionsPublicationOutcome
import com.openbank.sanctions.application.port.out.SanctionsPublicationPermit
import com.openbank.sanctions.domain.model.SanctionsList
import com.openbank.sanctions.domain.model.SanctionsListType
import com.openbank.sanctions.domain.model.UpdateSanctionsListRequest
import com.openbank.sanctions.infrastructure.persistence.repository.SanctionsImportPublicationFence
import com.openbank.sanctions.infrastructure.persistence.repository.SanctionsListRepositoryImpl
import io.quarkus.logging.Log
import io.quarkus.runtime.Startup
import io.quarkus.scheduler.Scheduled
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.ws.rs.NotFoundException
import kotlinx.coroutines.CancellationException
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private suspend fun SanctionsListRepositoryImpl.requireList(listType: String): SanctionsList =
    findByListType(listType) ?: throw NotFoundException("Sanctions list not found: $listType")

private val INCOMPLETE_IMPORTS = setOf(ListImportOutcome.FAILED_KEPT_EXISTING, ListImportOutcome.EMPTY_FEED)

@Suppress("TooManyFunctions") // one use-case service: CRUD, refresh orchestration and the scheduler tick
// @Startup: the heartbeat gauge must exist from boot, not from the first request that touches this lazy bean.
@Startup
@ApplicationScoped
class SanctionsListService(
    private val repo: SanctionsListRepositoryImpl,
    private val importer: SanctionsImportService,
    private val clock: Clock,
    private val publisher: SanctionsChangePublisher,
    private val publicationFence: SanctionsImportPublicationFence? = null,
    metrics: DomainMetrics? = null,
) {
    // Null in unit tests that build the service by hand; the CDI constructor always supplies it.
    private val liveness = metrics?.registerWorkflowLiveness(
        "sanctions-list-refresh",
        Duration.ofSeconds(REFRESH_TICK_SECONDS),
    )

    // Lists whose last refresh / publication attempt did not succeed. In memory by necessity: a thrown
    // refresh persists nothing. A restart clears them, but a restart also re-zeroes the gauge.
    private val refreshUnhealthy: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val publishUnhealthy: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // CDI entry point: injects the production UTC clock. Tests use the primary constructor with a
    // fixed Clock for deterministic timestamps (ADR-0100 Layer 1).
    @Inject
    constructor(
        repo: SanctionsListRepositoryImpl,
        importer: SanctionsImportService,
        publisher: SanctionsChangePublisher,
        publicationFence: SanctionsImportPublicationFence,
        metrics: DomainMetrics,
    ) : this(repo, importer, Clock.systemUTC(), publisher, publicationFence, metrics)

    suspend fun listAll(): List<SanctionsList> = repo.listSanctionsLists()

    suspend fun getById(id: UUID): SanctionsList? = repo.findSanctionsListById(id)

    suspend fun update(id: UUID, req: UpdateSanctionsListRequest): SanctionsList? {
        val normalizedDays = normalizeCronDays(req.cronDays)
        validateCron(req.cronHour, req.cronMinute, normalizedDays)
        val normalizedSourceUrl = req.sourceUrl?.trim()?.takeIf { it.isNotEmpty() }
        return repo.updateSanctionsList(
            id,
            req.enabled,
            normalizedSourceUrl,
            req.cronHour,
            req.cronMinute,
            normalizedDays,
        )
    }

    /**
     * [waitForOwner] = false is the HTTP trigger's mode (#14780): if another refresh of the same
     * list holds the fence, fail at once with [com.openbank.sanctions.domain.model.SanctionsRefreshInProgress]
     * (409) instead of queueing a second full in-request import behind it. The scheduler waits.
     *
     * [onDeferred] is invoked when the list did NOT actually refresh (FAILED_KEPT_EXISTING /
     * EMPTY_FEED / an inherited incomplete import). Such a refresh returns normally, so without
     * the callback a caller cannot tell it from success.
     */
    suspend fun refresh(listType: String, waitForOwner: Boolean = true, onDeferred: () -> Unit = {}): SanctionsList =
        refresh(listType, waitForOwner, onDeferred, progress = null)

    private suspend fun refresh(
        listType: String,
        waitForOwner: Boolean,
        onDeferred: () -> Unit,
        progress: RefreshProgress?,
    ): SanctionsList {
        Log.info("Manual refresh triggered for list: $listType")
        val list = repo.requireList(listType)
        val enumType = runCatching { SanctionsListType.valueOf(listType) }.getOrNull()
        suspend fun markCompleted(
            result: ListImportResult,
            currentList: SanctionsList,
            permit: SanctionsPublicationPermit? = null,
        ): SanctionsList {
            // Key on the outcome, never on "count > 0" (issue #8362 / #4348): only IMPORTED means
            // the usable feed count is known. Other outcomes cannot establish a new population,
            // so retain the prior reported count; committed partial changes are journaled separately.
            val count = if (result.outcome == ListImportOutcome.IMPORTED) {
                result.entriesImported
            } else {
                currentList.lastEntryCount ?: 0
            }
            val marked = if (permit == null) {
                repo.markUpdated(listType, count)
            } else {
                repo.markUpdatedFenced(listType, count, permit)
            }
            val completed = marked
                ?: throw IllegalStateException("Failed to persist sanctions list refresh for $listType")
            progress?.imported = result.outcome == ListImportOutcome.IMPORTED
            return completed
        }
        if (enumType == null) {
            return repo.markUpdated(listType, list.lastEntryCount ?: 0)
                ?: throw IllegalStateException("Failed to persist sanctions list refresh for $listType")
        }
        // The metadata write belongs to the same fenced refresh as import and publication.
        // Releasing the fence first lets an older pod overwrite a newer refresh's entry count.
        if (publicationFence != null) {
            return publicationFence.duringRefresh(enumType, waitForOwner) { permit ->
                // A queued refresh may wait for another pod to finish. Read the list only
                // after ownership passes, so a failed import cannot restore an older count.
                val currentList = repo.requireList(listType)
                val result = importer.importList(enumType, currentList.sourceUrl, permit)
                // A no-feed outcome may finish an ordinary seed/FATF refresh, but it cannot
                // certify a previous partial import whose committed journal is still fenced.
                if (result.outcome in INCOMPLETE_IMPORTS ||
                    (permit.inheritedIncomplete && result.outcome != ListImportOutcome.IMPORTED)
                ) {
                    permit.deferUntilNextRefresh()
                    val deferred = checkNotNull(repo.markRetryPendingFenced(listType, permit)) {
                        "Failed to defer sanctions list refresh for $listType"
                    }
                    onDeferred()
                    return@duringRefresh deferred
                }
                val publication = publisher.publishFenced(currentList.id, enumType, permit)
                progress?.onPublication?.invoke(publication)
                markCompleted(result, currentList, permit)
            }
        }
        // Unit-test constructor exercises the same orchestration with a mocked publisher.
        val result = importer.importList(enumType, list.sourceUrl)
        if (result.outcome in INCOMPLETE_IMPORTS) {
            onDeferred()
        } else {
            val publication = publisher.publishPending(list.id, enumType)
            progress?.onPublication?.invoke(publication)
        }
        return markCompleted(result, list)
    }

    /**
     * #9048: request a refresh of every enabled list and answer immediately. The endpoint cannot
     * afford to run the imports synchronously — a full sweep of all feeds can take far longer
     * than any sane HTTP timeout, so the request used to hang until the proxy gave up while the
     * imports kept running in the background, and the caller could not tell whether anything had
     * happened. Instead we set a `refreshRequestedAt` flag on every enabled list; the scheduled
     * loop treats a flagged list as due and runs the real imports one list at a time, clearing the
     * flag via markUpdated as each completes. Per-list progress stays queryable through each
     * list's lastUpdatedAt.
     */
    suspend fun requestRefreshAll(): Int {
        Log.info("Refresh requested for all enabled sanctions lists (deferred to scheduler)")
        return repo.requestRefreshAll()
    }

    /**
     * Single-list form of [requestRefreshAll], the same mechanism: flag the list and answer
     * immediately; the scheduler runs the import on its next tick, through the same fenced
     * [refresh]. Served by the v2 trigger only. The v1 operation still imports inside the request
     * (its contract promises the refreshed list), and one large feed (PEP_GLOBAL) can outlive a
     * client timeout there — callers that need a bounded request use v2 (#14780).
     *
     * A DISABLED list is refused (422): the scheduler only refreshes enabled lists, so flagging
     * one would accept a request that nothing will ever carry out. Returns the list in its
     * PRE-refresh state with the flag set.
     */
    suspend fun requestRefresh(listType: String): SanctionsList {
        val list = repo.requireList(listType)
        check(list.enabled) { "Sanctions list $listType is disabled; enable it before requesting a refresh" }
        Log.info("Refresh requested for sanctions list $listType (deferred to scheduler)")
        check(repo.requestRefresh(listType) == 1) { "Sanctions list $listType could not be flagged for refresh" }
        return repo.requireList(listType)
    }

    /**
     * Legacy v1 variant of the same request: flags the lists exactly like [requestRefreshAll] but
     * returns the enabled lists (200 + array) so the v1 contract SHAPE survives the deprecation
     * window (docs/03-api: a breaking change moves to /api/v2 while v1 runs in parallel). The
     * returned lists are the PRE-refresh state — v1 could no longer keep its old post-refresh
     * semantics anyway, because those semantics were the defect: they required the imports to
     * finish inside the request.
     */
    suspend fun requestRefreshAllLegacy(): List<SanctionsList> {
        requestRefreshAll()
        return repo.listSanctionsLists().filter { it.enabled }
    }

    /**
     * Scheduled refresh: checks cron schedule per list, calls the real importer.
     * Runs every 60s but only triggers a list when its cron time matches.
     *
     * Implemented as a plain `suspend fun` (Quarkus's scheduler has native Kotlin-coroutine
     * support — same pattern as [com.openbank.libs.persistence.outbox.AbstractOutboxDispatcher]
     * subclasses fleet-wide). An earlier Uni-pipeline version could not call the suspend
     * [SanctionsImportService.importList] from inside a `transformToUniAndConcatenate` lambda and
     * was left as a stub that always fed `0` into the importer branch — so the scheduled path
     * never actually imported anything, even once real source URLs were registered. Each due
     * list is refreshed sequentially and a failure on one list is logged and does not stop the
     * others (a network hiccup on one feed must not block the rest of the fleet's screening data).
     */
    @Scheduled(every = "60s", delayed = "30s", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    @Suppress("TooGenericExceptionCaught")
    // Deliberately broad: refresh() can throw the two exceptions it documents (NotFoundException,
    // IllegalStateException) but this scheduled loop must also survive whatever the reactive
    // Postgres/Vert.x layer throws on a transient DB hiccup for one list — the fleet-established
    // pattern for "one item's failure must not abort the batch" (see CopilotChatService,
    // SepaPaymentActivitiesImpl, VerificationCaseService, and others with the same suppress). A
    // failure here is logged and the list is simply retried on its next due tick.
    suspend fun scheduledRefresh() {
        val now = ZonedDateTime.now(clock).withSecond(0).withNano(0)
        var completed = 0
        for (list in discoverLists()) {
            try {
                refreshOrDrain(list, now) { completed++ }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (ex: Exception) {
                // Remember WHICH attempt failed: the cron minute passes, so the next tick finds
                // nothing due and would otherwise read as healthy a minute after the failure.
                val refreshFailed = list.enabled && list.isDueForScheduledRefresh(now)
                val failed = if (refreshFailed) refreshUnhealthy else publishUnhealthy
                failed.add(list.listType)
                // observed-by: every enabled list is revisited on the next tick. Pending journal
                // evidence is retained on failure and retried even outside the feed's cron minute.
                // Aborting the sweep would let one unavailable list starve the other lists.
                Log.warnf(
                    "Scheduled refresh or publication failed for %s (%s: %s) — will retry next tick",
                    list.listType,
                    ex.javaClass.simpleName,
                    ex.message,
                )
            }
        }
        // A daily refresh failure remains visible on subsequent idle ticks until that list recovers.
        liveness?.recordRun(
            succeeded = completed,
            failedByReason = mapOf("refresh" to refreshUnhealthy.size, "publication" to publishUnhealthy.size),
        )
    }

    @Suppress("TooGenericExceptionCaught") // Discovery failure aborts the tick before any work.
    private suspend fun discoverLists(): List<SanctionsList> = try {
        repo.listSanctionsLists()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        liveness?.recordRun(succeeded = 0, failedByReason = mapOf("discovery" to 1))
        throw failure
    }

    private suspend fun refreshOrDrain(list: SanctionsList, now: ZonedDateTime, onCompleted: () -> Unit) {
        if (list.enabled && list.isDueForScheduledRefresh(now)) {
            Log.infof("Scheduled refresh for %s", list.listType)
            // A deferred refresh returns normally, so it is reported through the callback.
            var deferred = false
            val progress = RefreshProgress { publication ->
                if (publication == SanctionsPublicationOutcome.PUBLISHED) onCompleted()
                recordPublicationHealth(list.listType, publication)
            }
            refresh(list.listType, waitForOwner = true, onDeferred = { deferred = true }, progress = progress)
            if (deferred) refreshUnhealthy.add(list.listType) else refreshUnhealthy.remove(list.listType)
            if (progress.imported) onCompleted()
            return
        }
        // A disabled feed owes no refresh, so it cannot hold the heartbeat stale.
        if (!list.enabled) refreshUnhealthy.remove(list.listType)
        // A disabled feed can still have committed changes from a previous import.
        // Drain its journal without importing or waiting for the feed to be enabled.
        val type = LIST_TYPES[list.listType] ?: return
        val publication = publisher.publishPending(list.id, type)
        if (publication == SanctionsPublicationOutcome.PUBLISHED) onCompleted()
        recordPublicationHealth(list.listType, publication)
    }

    private fun recordPublicationHealth(listType: String, publication: SanctionsPublicationOutcome) {
        when (publication) {
            SanctionsPublicationOutcome.NO_CHANGES,
            SanctionsPublicationOutcome.PUBLISHED,
            -> publishUnhealthy.remove(listType)
            SanctionsPublicationOutcome.WITHHELD, SanctionsPublicationOutcome.DEFERRED -> publishUnhealthy.add(listType)
        }
    }

    private class RefreshProgress(val onPublication: (SanctionsPublicationOutcome) -> Unit) {
        var imported = false
    }

    private fun normalizeCronDays(raw: String?): String? {
        if (raw == null) return null
        val normalized = raw.split(',')
            .map { token -> token.trim().uppercase() }
            .filter { token -> token.isNotEmpty() }
            .distinct()

        require(normalized.isNotEmpty()) { "cronDays must contain at least one valid day" }
        require(normalized.all { it in ALLOWED_DAYS }) { "cronDays contains unsupported day value" }

        return normalized.joinToString(",")
    }

    private fun validateCron(hour: Int?, minute: Int?, days: String?) {
        require(hour == null || hour in 0..23) { "cronHour must be between 0 and 23" }
        require(minute == null || minute in 0..59) { "cronMinute must be between 0 and 59" }
        if (days != null) {
            require(days.split(',').all { it in ALLOWED_DAYS }) { "cronDays contains unsupported day value" }
        }
    }

    private fun SanctionsList.isDueForScheduledRefresh(now: ZonedDateTime): Boolean {
        if (!enabled) return false
        // #9048: an explicit refresh request overrides the cron schedule — the operator asked for
        // this list now, so the next tick picks it up regardless of hour/day.
        if (refreshRequestedAt != null) return true
        val currentDay = now.dayOfWeek.name.take(3)
        if (currentDay !in cronDays.split(',').filter { it.isNotBlank() }) return false
        if (now.hour != cronHour || now.minute != cronMinute) return false

        val lastRun = lastUpdatedAt ?: return true
        // Read the last run in the SAME zone as [now] — which is the injected clock's zone, UTC in
        // production. This comparison is a same-minute equality on (year, dayOfYear, hour, minute):
        // it is only meaningful if both sides are in one zone, and it used to read `now` from the
        // clock and `lastRunAt` from ZoneId.systemDefault(). Those agree only when the JVM default
        // happens to be UTC, so on any other host the de-duplication compared two different
        // clocks and was wrong in BOTH directions: a just-completed run read as not-yet-run (the
        // list re-imports on the next tick inside the due minute), and an unrelated run offset by
        // exactly the zone offset read as already-run (the due refresh is skipped). Not a zone
        // choice: taking the zone from `now` makes both sides one zone by construction.
        val lastRunAt = ZonedDateTime.ofInstant(lastRun, now.zone)
        return !(
            lastRunAt.year == now.year &&
                lastRunAt.dayOfYear == now.dayOfYear &&
                lastRunAt.hour == now.hour &&
                lastRunAt.minute == now.minute
            )
    }

    companion object {
        private val LIST_TYPES = SanctionsListType.entries.associateBy { it.name }
        private const val REFRESH_TICK_SECONDS = 60L
        private val ALLOWED_DAYS = setOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
    }
}
