// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.client

import com.openbank.lending.application.port.out.AccountingDayClosedException
import com.openbank.lending.infrastructure.servicing.LendingCloseJobs
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.resteasy.reactive.RestResponse

/**
 * Resilience boundary around the ledger-service call (mirrors the transaction-service guard). The
 * journal POST is idempotent on `idempotencyKey`, so retries are safe; the circuit breaker stops
 * hammering a degraded ledger and lets the caller fail fast (DORA Art. 11 operational resilience).
 *
 * A closed accounting day is an answer about the request and not about the ledger's health: it surfaces as
 * [AccountingDayClosedException], which is neither retried nor counted by the breaker.
 */
@ApplicationScoped
class LedgerCallGuard(@RestClient private val ledgerClient: LedgerRestClient) {

    @Retry(maxRetries = 3, delay = 500, jitter = 100, abortOn = [AccountingDayClosedException::class])
    @Timeout(2000)
    @CircuitBreaker(
        requestVolumeThreshold = 5,
        failureRatio = 0.5,
        delay = 10000,
        skipOn = [AccountingDayClosedException::class],
    )
    fun postJournal(request: PostJournalRequest): Uni<JournalResponse> =
        ledgerClient.postJournal(request).namingClosedDay()

    /**
     * [postJournal] keeping the response headers (#10904). A retry after a lost response answers
     * `Idempotent-Replayed: true` for a journal the FIRST attempt booked, so a replay here means "the
     * ledger already held it", which is what an operator acting on the result needs to know.
     */
    @Retry(maxRetries = 3, delay = 500, jitter = 100, abortOn = [AccountingDayClosedException::class])
    @Timeout(2000)
    @CircuitBreaker(
        requestVolumeThreshold = 5,
        failureRatio = 0.5,
        delay = 10000,
        skipOn = [AccountingDayClosedException::class],
    )
    fun postJournalWithHeaders(request: PostJournalRequest): Uni<RestResponse<JournalResponse>> =
        ledgerClient.postJournalWithHeaders(request).namingClosedDay()

    private fun <T> Uni<T>.namingClosedDay(): Uni<T> =
        onFailure { LendingCloseJobs.isClosedDayRejection(it) }.transform { AccountingDayClosedException(it) }
}
