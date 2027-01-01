// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.transaction.infrastructure.client

import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import com.openbank.libs.synthetic.SyntheticTaint
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import java.util.UUID

@ApplicationScoped
class LedgerCallGuard(@RestClient private val ledgerClient: LedgerRestClient) {

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Journal writes use a five-call breaker with a ten-second recovery window",
    )
    @Retry(maxRetries = 3, delay = 500, jitter = 100)
    @Timeout(2000)
    @CircuitBreaker(requestVolumeThreshold = 5, failureRatio = 0.5, delay = 10000)
    fun postJournal(request: PostJournalRequest, synthetic: Boolean = false): Uni<JournalResponse> = if (synthetic) {
        ledgerClient.postSyntheticJournal(request, SyntheticTaint.headerValue())
    } else {
        ledgerClient.postJournal(request)
    }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Branch payments have a separate retry budget outside the journal breaker",
    )
    @Retry(maxRetries = 3, delay = 500, jitter = 100)
    @Timeout(2000)
    fun postBranchPayment(request: BranchPaymentRequest, synthetic: Boolean): Uni<BranchPaymentReceipt> =
        if (synthetic) {
            ledgerClient.postSyntheticBranchPayment(request, SyntheticTaint.headerValue())
        } else {
            ledgerClient.postBranchPayment(request, null)
        }

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Booked journals retain the posting key across three retries with a 500 ms delay",
    )
    @Retry(maxRetries = 3, delay = 500, jitter = 100)
    @Timeout(2000)
    @CircuitBreaker(requestVolumeThreshold = 5, failureRatio = 0.5, delay = 10000)
    fun postBookedJournal(request: BookedJournalRequest): Uni<JournalResponse> = ledgerClient.postBookedJournal(
        request,
        request.journal.idempotencyKey,
        SyntheticTaint.TRUE_VALUE.takeIf { request.synthetic },
    )

    /**
     * The posting of a dispute refund: one bounded attempt whose answer reaches the caller as the
     * ledger gave it, because a final refusal hands the refund to staff. Any other failure is retried
     * by the workflow, with a growing pause and under the same idempotency key.
     */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "the workflow retries; a refusal must arrive unchanged")
    @Timeout(2000)
    fun postRefundJournal(request: PostJournalRequest, synthetic: Boolean): Uni<JournalResponse> = if (synthetic) {
        ledgerClient.postSyntheticJournal(request, SyntheticTaint.headerValue())
    } else {
        ledgerClient.postJournal(request)
    }

    /** [postRefundJournal] for a refund with booking attribution. */
    @ResilienceProfile(ResilienceProfiles.CUSTOM, reason = "the workflow retries; a refusal must arrive unchanged")
    @Timeout(2000)
    fun postBookedRefundJournal(request: BookedJournalRequest): Uni<JournalResponse> = ledgerClient.postBookedJournal(
        request,
        request.journal.idempotencyKey,
        SyntheticTaint.TRUE_VALUE.takeIf { request.synthetic },
    )

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Journal lookups use two short retries outside the posting breaker",
    )
    @Retry(maxRetries = 2, delay = 300)
    @Timeout(2000)
    fun journalsOf(transactionId: UUID): Uni<List<JournalResponse>> = ledgerClient.getJournalsOf(transactionId)

    @ResilienceProfile(
        ResilienceProfiles.CUSTOM,
        reason = "Reversals use two retries at 300 ms outside the posting breaker",
    )
    @Retry(maxRetries = 2, delay = 300)
    @Timeout(2000)
    fun reverseJournal(journalId: UUID, request: ReverseJournalRequest): Uni<JournalResponse> =
        ledgerClient.reverseJournal(journalId, request)
}
