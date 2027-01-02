// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.psd2.infrastructure.client

import com.openbank.clients.transaction.TransactionCallOutcome
import com.openbank.clients.transaction.TransactionClient
import com.openbank.clients.transaction.api.TransactionsApi
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.clients.transaction.model.TransactionSearchResult
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.web.SyntheticTaintClientFilter
import com.openbank.psd2.application.port.out.TransactionHistoryClient
import com.openbank.psd2.application.port.out.TransactionSlice
import com.openbank.psd2.application.port.out.TransactionWindow
import com.openbank.psd2.domain.model.BookingStatus
import com.openbank.psd2.domain.model.ObAmount
import com.openbank.psd2.domain.model.ObTransaction
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/**
 * transaction-service, GENERATED from its own `openapi.yaml` (`openbank-client-transaction`, ADR-0319),
 * read through [TransactionClient]. Principal: Keycloak client `openbank-psd2` (named oidc-client `m2m`),
 * granted `transaction.search` alone in `transaction_rest_ext.rego`.
 */
@RegisterRestClient(configKey = "transaction-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
@OidcClientFilter("m2m")
interface TransactionServiceRestClient : TransactionsApi

private const val SEARCH_TIMEOUT_MS = 5000L

@ApplicationScoped
@ResilienceProfile(
    ResilienceProfiles.CUSTOM,
    reason = "History searches allow one retry with a 5 s timeout per attempt",
)
class TransactionServiceGateway(@RestClient rest: TransactionServiceRestClient) {
    private val client = TransactionClient(rest)

    @CircuitBreaker(requestVolumeThreshold = 10, failureRatio = 0.5, delay = 5000, successThreshold = 2)
    @Retry(maxRetries = 1, delay = 300, jitter = 100)
    @Timeout(SEARCH_TIMEOUT_MS)
    suspend fun search(accountId: UUID, window: TransactionWindow): TransactionSearchResult {
        val outcome = client.search(accountId, window.dateFrom, window.dateTo, window.limit, window.offset)
            .awaitSuspending()
        val success = outcome as? TransactionCallOutcome.HttpSuccess
            ?: error("transaction search was refused")
        return success.body ?: throw IllegalStateException("transaction search body unreadable", success.bodyError)
    }
}

@ApplicationScoped
class RestTransactionHistoryClient(private val gateway: TransactionServiceGateway) : TransactionHistoryClient {

    override suspend fun getTransactions(accountId: UUID, window: TransactionWindow): TransactionSlice =
        authoritative("transaction-service") {
            val rows = requireNotNull(gateway.search(accountId, window).data) { "transaction search without data" }
            TransactionSlice(
                transactions = rows.filter { it.belongsTo(window) }
                    .flatMap { it.toEntries(accountId) }
                    .filter { window.bookingStatus.covers(it) },
                // Judged on the rows the upstream returned, not on what survives the status filter.
                hasMore = rows.size >= window.limit,
                oldest = rows.lastOrNull()?.takeIf { rows.size >= window.limit }?.let { it.initiated() },
            )
        }

    /** Rows initiated after the list was opened push older ones to later offsets; both are left out here. */
    private fun TransactionResponse.belongsTo(window: TransactionWindow): Boolean =
        window.notAfter == null || !initiated().isAfter(window.notAfter)

    private fun TransactionResponse.initiated(): Instant =
        requireNotNull(initiatedAt) { "transaction without an initiation time" }.toInstant()

    /** One entry per movement on this account; a currency exchange within the account has two. */
    private fun TransactionResponse.toEntries(accountId: UUID): List<ObTransaction> {
        val bookingStatus = when (status) {
            // A reversed transaction WAS booked; its reversal is a separate booked entry.
            "COMPLETED", "REVERSED" -> BookingStatus.BOOKED
            "PENDING", "PROCESSING" -> BookingStatus.PENDING
            "FAILED" -> return emptyList()
            else -> error("unknown transaction status")
        }
        val legs = exchangeLegs.orEmpty()
        if (legs.isNotEmpty()) {
            return legs.map { leg ->
                val outgoing = requireNotNull(leg.direction).value == "DBIT"
                entry(bookingStatus, signed(requireNotNull(leg.amount), outgoing), requireNotNull(leg.currencyCode))
            }
        }
        val outgoing = when (accountId) {
            targetAccountId -> false
            sourceAccountId -> true
            else -> error("transaction does not touch the requested account")
        }
        return listOf(entry(bookingStatus, signed(requireNotNull(amount), outgoing), requireNotNull(currencyCode)))
    }

    /** Berlin Group: the amount of a debit entry is negative. */
    private fun signed(amount: BigDecimal, outgoing: Boolean) = if (outgoing) amount.abs().negate() else amount.abs()

    private fun TransactionResponse.entry(bookingStatus: BookingStatus, amount: BigDecimal, currency: String) =
        ObTransaction(
            transactionId = requireNotNull(id) { "transaction without an id" }.toString(),
            entryReference = referenceNumber,
            bookingDate = bookingDate.takeIf { bookingStatus == BookingStatus.BOOKED },
            valueDate = valueDate,
            transactionAmount = ObAmount(currency, amount),
            creditorName = null,
            creditorAccount = null,
            debtorName = null,
            debtorAccount = null,
            remittanceInformationUnstructured = description,
            bankTransactionCode = null,
            bookingStatus = bookingStatus.name,
        )

    private fun BookingStatus.covers(entry: ObTransaction) = this == BookingStatus.BOTH || name == entry.bookingStatus
}
