// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.swift.infrastructure.client

import com.openbank.clients.transaction.TransactionCallOutcome
import com.openbank.clients.transaction.TransactionClient
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.swift.application.port.out.AccountDebit
import com.openbank.swift.application.port.out.AccountDebitPort
import com.openbank.swift.application.port.out.AccountDebitsUnavailableException
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.time.Instant
import java.util.UUID

/**
 * Reads the debits of an account from transaction-service, newest first, until it reaches one
 * older than asked for. The booking date is not used as a filter: a correction can be dated back.
 * Anything short of a complete list is an error, never an empty answer.
 */
@ApplicationScoped
class AccountDebitAdapter(@RestClient client: TransactionServiceClient) : AccountDebitPort {
    private val transactions = TransactionClient(client)

    override suspend fun debitsSince(accountId: UUID, since: Instant): List<AccountDebit> {
        val found = mutableListOf<TransactionResponse>()
        repeat(MAX_PAGES) { page ->
            val rows = page(accountId, page * PAGE_SIZE)
            found += rows.filterNot { it.initiatedAt?.toInstant()?.isBefore(since) == true }
            val reachedOlder = rows.any { it.initiatedAt?.toInstant()?.isBefore(since) == true }
            if (reachedOlder || rows.size < PAGE_SIZE) return found.filter { it.debits(accountId) }.map(::toDebit)
        }
        throw AccountDebitsUnavailableException("more than ${MAX_PAGES * PAGE_SIZE} transactions to check")
    }

    private suspend fun page(accountId: UUID, offset: Int): List<TransactionResponse> {
        val outcome = search(accountId, offset)
        val rows = (outcome as? TransactionCallOutcome.HttpSuccess)?.takeIf { it.status == HTTP_OK }?.body?.`data`
        return rows ?: throw AccountDebitsUnavailableException("transaction-service gave no usable list")
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun search(accountId: UUID, offset: Int) = try {
        transactions.search(accountId, dateFrom = null, dateTo = null, limit = PAGE_SIZE, offset = offset)
            .awaitSuspending()
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: Exception) {
        throw AccountDebitsUnavailableException("transaction-service did not answer", ex)
    }

    /** A reversed debit still counts: somebody handled this account by hand. */
    private fun TransactionResponse.debits(accountId: UUID) = sourceAccountId == accountId && status != FAILED

    private fun toDebit(row: TransactionResponse) =
        AccountDebit(row.id, row.amount, listOfNotNull(row.description, row.referenceNumber))

    private companion object {
        const val PAGE_SIZE = 200
        const val MAX_PAGES = 25
        const val HTTP_OK = 200
        const val FAILED = "FAILED"
    }
}
