// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.client

import com.openbank.transaction.application.port.out.LedgerJournalLineView
import com.openbank.transaction.application.port.out.LedgerJournalPort
import com.openbank.transaction.application.port.out.LedgerJournalUnavailableException
import com.openbank.transaction.application.port.out.LedgerJournalView
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.Duration
import java.time.LocalDate
import java.util.UUID

/**
 * ADR-0392: the record-only check's only ledger call, a GET. No retry here on purpose: the
 * producer's outbox owns retry with backoff (ADR-0392 3a), so a 404 or 5xx is reported to it at once.
 */
@ApplicationScoped
class LedgerJournalAdapter(@RestClient private val ledgerClient: LedgerRestClient) : LedgerJournalPort {

    @Suppress("TooGenericExceptionCaught")
    override suspend fun findJournal(journalId: UUID): LedgerJournalView? {
        val entry = try {
            read(journalId).awaitSuspending()
        } catch (e: WebApplicationException) {
            if (e.response?.status == NOT_FOUND) return null
            throw LedgerJournalUnavailableException("ledger answered ${e.response?.status}", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Exception, not RuntimeException: a refused connection is a checked
            // java.net.ConnectException and must still become the retryable answer, not a 500.
            throw LedgerJournalUnavailableException("ledger journal read failed: ${e.javaClass.simpleName}", e)
        }
        val synthetic = entry.synthetic
            ?: throw LedgerJournalUnavailableException("ledger journal omits synthetic classification")
        return LedgerJournalView(
            id = entry.id,
            transactionId = entry.transactionId,
            status = entry.status,
            entryDate = LocalDate.parse(entry.entryDate),
            valueDate = LocalDate.parse(entry.valueDate),
            lines = entry.lines.map { LedgerJournalLineView(it.subAccountId, it.side, it.amount, it.currencyCode) },
            originSubmitter = entry.origin?.submitter?.takeIf { it.isNotBlank() },
            synthetic = synthetic,
        )
    }

    // A Uni-level deadline, not @Timeout: a fault-tolerance interceptor does not apply to a call
    // from inside the same bean, so an annotated helper here would carry no bound at all.
    private fun read(journalId: UUID): Uni<JournalEntryView> =
        ledgerClient.getJournal(journalId).ifNoItem().after(READ_TIMEOUT).fail()
}

private const val NOT_FOUND = 404
private val READ_TIMEOUT: Duration = Duration.ofSeconds(2)
