// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.legalprocess.isds

import com.openbank.legalprocess.LegalDeliveryOutcome
import com.openbank.legalprocess.PostgresLegalDeliveryInbox
import org.jboss.logging.Logger
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * One mailbox's intake cycle: discover (paginated, never saturates), import pending messages,
 * then re-fetch delivery info that has not reached a final state. Failures are classified,
 * counted and logged (no message content or identifiers), never swallowed silently.
 */
@Suppress("TooManyFunctions")
internal class IsdsMailboxPoll(
    private val store: PostgresIsdsPoll,
    private val inbox: PostgresLegalDeliveryInbox,
    private val client: IsdsSoapDownloads,
    private val verifier: IsdsSignatureVerifier,
    private val mailbox: String,
    private val firstFrom: Instant,
    private val metrics: IsdsPollMetrics = IsdsPollMetrics(null, mailbox),
    private val pageLimit: Int = PAGE_LIMIT,
) {
    /** True when the most recent run of this instance discovered its window successfully. */
    @Volatile
    var lastDiscoveryOk: Boolean = false
        private set

    /** Startup seeding of the last-complete gauge from what the database actually recorded. */
    fun seedMetrics() {
        store.lastComplete(mailbox)?.let(metrics::completed)
        metrics.pendingAge(store.oldestPendingAgeSeconds(mailbox))
    }

    /** @return the run id, or null when nothing ran (lease held elsewhere, or window empty). */
    fun run(now: Instant): UUID? = leased("POLL") { holder ->
        val cursor = store.cursor(mailbox) ?: firstFrom
        val through = minOf(now, cursor.plus(WINDOW))
        if (through <= cursor) return@leased null
        val from = maxOf(firstFrom, cursor.minus(OVERLAP))
        val run = store.start(mailbox, "POLL", from, through)
        val discovery = discoverProgressing(run, from, through, holder)
        importPending(run, holder)
        refreshDeliveryInfo(holder)
        close("POLL", run, discovery)
    }

    /**
     * Re-lists the last 90 days (ISDS deletes messages after 90 days) day by day and enqueues any
     * message that is neither stored nor pending — the gap catcher for anything the cursor missed.
     */
    fun reconcile(now: Instant): UUID? = leased("RECONCILE") { holder ->
        val from = maxOf(firstFrom, now.minus(RECONCILE_SPAN))
        if (now <= from) return@leased null
        val run = store.start(mailbox, "RECONCILE", from, now)
        val ids = mutableSetOf<String>()
        var failure: IsdsFailureKind? = null
        var day = from
        var span = Duration.ofDays(1)
        while (day < now && failure == null) {
            val end = minOf(now, day.plus(span))
            try {
                ids += discover(day, end, holder)
                day = end
                span = Duration.ofDays(1)
            } catch (@Suppress("SwallowedException") e: Saturated) {
                // A busy day: halve the slice and retry the same start, as the poll does.
                span = span.dividedBy(2)
                if (span < MIN_WINDOW) failure = IsdsFailureKind.SATURATED
            } catch (e: IsdsCallException) {
                failure = e.kind
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            } catch (@Suppress("SwallowedException") e: SQLException) {
                failure = IsdsFailureKind.STORAGE
            }
        }
        if (Thread.currentThread().isInterrupted) return@leased close("RECONCILE", run, Discovery.Interrupted)
        val outcome = if (failure == null) {
            val enqueued = store.recordDiscovery(mailbox, run, ids)
            metrics.discovered(enqueued)
            if (enqueued > 0) LOG.warnf("ISDS reconciliation enqueued %d missed messages (run %s)", enqueued, run)
            Discovery.Ok
        } else {
            recordFailure(failure, run)
            Discovery.Failed(failure)
        }
        close("RECONCILE", run, outcome)
    }

    private fun leased(kind: String, body: (UUID) -> UUID?): UUID? {
        // Liveness only ever reflects THIS call: a skipped or empty run is not a success.
        lastDiscoveryOk = false
        val holder = store.tryLease(mailbox, LEASE_TTL)
        if (holder == null) {
            metrics.run(kind, "SKIPPED_LEASE_HELD")
            // Keep this pod's gauge measured, not frozen at its boot value.
            metrics.pendingAge(store.oldestPendingAgeSeconds(mailbox))
            return null
        }
        try {
            return body(holder)
        } finally {
            store.releaseLease(mailbox, holder)
        }
    }

    private sealed interface Discovery {
        data object Ok : Discovery

        data object Interrupted : Discovery

        data class Failed(val kind: IsdsFailureKind) : Discovery
    }

    /**
     * Discovers [from, through]. When even exhaustive pagination exceeds the page budget, the
     * window is halved and the run's window narrowed, so the cursor still advances — a busy
     * mailbox makes intake slower, never stuck.
     */
    private fun discoverProgressing(run: UUID, from: Instant, through: Instant, holder: UUID): Discovery {
        var end = through
        while (true) {
            try {
                val ids = discover(from, end, holder)
                if (end != through) store.narrow(run, end)
                metrics.discovered(store.recordDiscovery(mailbox, run, ids))
                return Discovery.Ok
            } catch (@Suppress("SwallowedException") e: Saturated) {
                // Not lost: saturation is the signal to halve the window and retry.
                val half = Duration.between(from, end).dividedBy(2)
                if (half < MIN_WINDOW) {
                    recordFailure(IsdsFailureKind.SATURATED, run)
                    return Discovery.Failed(IsdsFailureKind.SATURATED)
                }
                end = from.plus(half)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return Discovery.Interrupted
            } catch (e: IsdsCallException) {
                recordFailure(e.kind, run)
                return Discovery.Failed(e.kind)
            } catch (e: SQLException) {
                recordFailure(IsdsFailureKind.STORAGE, run, e)
                return Discovery.Failed(IsdsFailureKind.STORAGE)
            }
        }
    }

    private class Saturated : RuntimeException()

    private fun discover(from: Instant, to: Instant, holder: UUID): Set<String> {
        val ids = mutableSetOf<String>()
        var offset = 1
        repeat(MAX_PAGES) {
            if (!store.renewLease(mailbox, holder, LEASE_TTL)) {
                throw IsdsCallException(IsdsFailureKind.LEASE_LOST, "ISDS poll lease lost during discovery")
            }
            val page = client.received(from, to, offset, pageLimit)
            ids += page
            if (page.size < pageLimit) return ids
            offset += pageLimit
        }
        throw Saturated()
    }

    private fun importPending(run: UUID, holder: UUID) {
        val importer = IsdsImport(mailbox, client, inbox, verifier)
        for (id in store.pending(mailbox, IMPORT_BATCH)) {
            if (Thread.currentThread().isInterrupted || !store.renewLease(mailbox, holder, LEASE_TTL)) return
            if (store.alreadyStored(mailbox, id)) {
                store.complete(mailbox, id, run, imported = false)
                continue
            }
            store.attempted(mailbox, id)
            when (val outcome = fetch(importer, id, run)) {
                null -> Unit
                LegalDeliveryOutcome.Conflict -> {
                    metrics.failure(IsdsFailureKind.STORAGE)
                    LOG.errorf("ISDS import conflict: stored evidence differs for a known delivery (run %s)", run)
                }
                is LegalDeliveryOutcome.Received -> {
                    store.complete(mailbox, id, run, imported = true)
                    metrics.imported()
                }
                is LegalDeliveryOutcome.Duplicate -> store.complete(mailbox, id, run, imported = false)
            }
        }
    }

    private fun fetch(importer: IsdsImport, id: String, run: UUID): LegalDeliveryOutcome? = try {
        importer.importMessage(id).also { outcome ->
            if (outcome is LegalDeliveryOutcome.Received) countUnverified(id)
        }
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        null
    } catch (e: IsdsCallException) {
        recordFailure(e.kind, run)
        null
    } catch (e: SQLException) {
        recordFailure(IsdsFailureKind.STORAGE, run, e)
        null
    }

    private fun countUnverified(id: String) {
        store.signatureStatuses(mailbox, id).forEach { (artifact, verified) ->
            if (!verified) metrics.unverified(artifact)
        }
    }

    private fun refreshDeliveryInfo(holder: UUID) {
        for (due in store.dueDeliveryChecks(mailbox, REFRESH_BATCH)) {
            if (Thread.currentThread().isInterrupted || !store.renewLease(mailbox, holder, LEASE_TTL)) return
            try {
                val signed = client.deliveryInfo(due.deliveryId)
                val check = verifier.verify(signed)
                val info = check.content?.let { IsdsDeliveryInfoParser.parse(it, due.deliveryId) }
                inbox.transact { db -> IsdsEvidenceSql.appendDeliveryInfo(db, due.receiptId, signed, check, info) }
                metrics.deliveryRefreshed()
                if (!check.verified) metrics.unverified("DELIVERY_INFO")
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            } catch (e: IsdsCallException) {
                recordFailure(e.kind, null)
            } catch (e: SQLException) {
                recordFailure(IsdsFailureKind.STORAGE, null, e)
            }
        }
    }

    private fun recordFailure(kind: IsdsFailureKind, run: UUID?, cause: Throwable? = null) {
        metrics.failure(kind)
        // Mailbox key and run id only: no message id, subject, sender or response body.
        LOG.warnf(
            "ISDS intake failure kind=%s mailbox=%s run=%s cause=%s",
            kind,
            mailbox,
            run,
            cause?.javaClass?.simpleName,
        )
    }

    private fun close(kind: String, run: UUID, discovery: Discovery): UUID {
        val forced = when {
            discovery is Discovery.Interrupted || Thread.currentThread().isInterrupted -> "INTERRUPTED"
            discovery is Discovery.Failed -> "DISCOVERY_FAILED"
            else -> null
        }
        val status = store.finish(mailbox, run, forced, (discovery as? Discovery.Failed)?.kind)
        lastDiscoveryOk = discovery == Discovery.Ok
        metrics.run(kind, status)
        if (kind == "POLL" && status == "COMPLETE") metrics.completed(Instant.now())
        metrics.pendingAge(store.oldestPendingAgeSeconds(mailbox))
        return run
    }

    companion object {
        private val LOG: Logger = Logger.getLogger(IsdsMailboxPoll::class.java)
        val WINDOW: Duration = Duration.ofHours(1)
        val OVERLAP: Duration = Duration.ofMinutes(2)
        val MIN_WINDOW: Duration = Duration.ofSeconds(1)
        val LEASE_TTL: Duration = Duration.ofMinutes(10)
        val RECONCILE_SPAN: Duration = Duration.ofDays(90)
        const val PAGE_LIMIT = 100
        const val MAX_PAGES = 50
        const val IMPORT_BATCH = 25
        const val REFRESH_BATCH = 50
    }
}
