// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.billing.infrastructure.adapter

import com.openbank.billing.application.port.out.LedgerPostingPort
import com.openbank.billing.domain.FeeJournalCommand
import com.openbank.billing.domain.FeeLedgerProtocol
import com.openbank.billing.domain.FeeReversalCommand
import com.openbank.billing.infrastructure.client.BillingFeeLedgerRestClient
import com.openbank.billing.infrastructure.client.BillingJournalFactory
import com.openbank.billing.infrastructure.client.BillingLedgerConfig
import com.openbank.billing.infrastructure.client.LedgerBillingFeeRequest
import com.openbank.billing.infrastructure.client.LedgerJournalEntryResponse
import com.openbank.billing.infrastructure.client.LedgerPostJournalRequest
import com.openbank.billing.infrastructure.client.LedgerRestClient
import com.openbank.libs.resilience.ResilienceProfile
import com.openbank.libs.resilience.ResilienceProfiles
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import org.eclipse.microprofile.config.inject.ConfigProperty
import org.eclipse.microprofile.faulttolerance.CircuitBreaker
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Real [LedgerPostingPort]: posts a fee charge to ledger-service as a balanced double-entry
 * journal (ADR-0143 step 2), the same `POST /api/v1/journals` contract every other money-path
 * service uses. Mirrors `openbank-settlement-service`'s `LedgerBookAdapter` /
 * `openbank-lending-service`'s `RestLedgerPostingAdapter` in structure and error handling.
 *
 * Resilience ([Retry]/[Timeout]/[CircuitBreaker]) sits directly on the ledger HTTP call as a
 * defense-in-depth boundary — the journal POST is idempotent on [FeeJournalCommand.idempotencyKey],
 * so a retry after a timeout is safe. This is IN ADDITION to (not instead of) the outbox
 * dispatcher's own resilience annotations on `publishWithResilience`: a call that exhausts
 * retries here still throws, which the dispatcher records as an outbox `markFailed` and retries
 * on its next scheduled tick — the outbox is the outer at-least-once loop, this is the inner
 * per-call circuit breaker.
 */
@ApplicationScoped
@ResilienceProfile(
    ResilienceProfiles.CUSTOM,
    reason = "Each fee operation uses a five-call breaker inside the outbox retry loop",
)
class LedgerPostingAdapter @Inject constructor(
    @RestClient private val ledgerClient: LedgerRestClient,
    private val config: BillingLedgerConfig,
    private val clock: Clock,
    /**
     * `openbank.billing.ledger.post-by-class`. FALSE (default) posts the explicit GL accounts every ledger
     * understands (2100 / 4003), so deploying billing before the ledger carrying the accounting class map
     * cannot make the ledger refuse every fee. Set TRUE once that ledger is live (ADR-0341 D3).
     */
    @ConfigProperty(name = "openbank.billing.ledger.post-by-class", defaultValue = "false")
    private val postByClass: Boolean,
    @RestClient private val typedLedgerClient: BillingFeeLedgerRestClient,
) : LedgerPostingPort {

    private val log = Logger.getLogger(LedgerPostingAdapter::class.java)

    override suspend fun post(command: FeeJournalCommand): UUID {
        if (command.ledgerProtocol == FeeLedgerProtocol.TYPED) {
            val body = LedgerBillingFeeRequest(
                BillingJournalFactory.customerPocketId(command.accountId),
                command.accountingClass,
                command.amount,
                command.currency,
            )
            return postTypedWithResilience(command.idempotencyKey, body).awaitSuspending().id
        }
        val request = BillingJournalFactory.buildRequest(
            command = command,
            systemActorId = config.systemActorId(),
            date = LocalDate.now(clock),
            postByClass = postByClass,
        )
        val response = postWithResilience(request = request).awaitSuspending()
        log.debugf(
            "ledger journal %s posted (%s) for fee idempotencyKey=%s",
            response.id,
            response.status,
            command.idempotencyKey,
        )
        return response.id
    }

    override suspend fun postReversal(command: FeeReversalCommand): UUID {
        if (command.ledgerProtocol == FeeLedgerProtocol.TYPED) {
            val original = checkNotNull(command.originalJournalId) {
                "typed fee reversal requires the original journal"
            }
            return reverseTypedWithResilience(original, command.idempotencyKey).awaitSuspending().id
        }
        val request = BillingJournalFactory.buildReversalRequest(
            command = command,
            systemActorId = config.systemActorId(),
            date = LocalDate.now(clock),
            postByClass = postByClass,
        )
        val response = postReversalWithResilience(request = request).awaitSuspending()
        log.debugf(
            "ledger reversal journal %s posted (%s) for fee reversal idempotencyKey=%s (original=%s)",
            response.id,
            response.status,
            command.idempotencyKey,
            command.originalIdempotencyKey,
        )
        return response.id
    }

    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    @CircuitBreaker(requestVolumeThreshold = CB_VOLUME_THRESHOLD, failureRatio = CB_FAILURE_RATIO, delay = CB_DELAY_MS)
    fun postWithResilience(request: LedgerPostJournalRequest): Uni<LedgerJournalEntryResponse> =
        ledgerClient.postJournal(request)

    // Same balanced-journal POST endpoint as the charge leg (a reversal is just another journal
    // with swapped sides, ADR-0143 phase 2e) — deliberately NOT ledger-service's own
    // POST /{journalId}/reverse endpoint, which is itself four-eyes gated (`ledger.reverse`) at
    // ledger's OWN principal; a service-to-service OIDC client-credentials caller has no human
    // "checker" distinct from the "maker" service account, so that second gate could never be
    // decided and would orphan a PENDING approval forever. Billing's own `billing.reverse`
    // four-eyes gate (BillingResource) is the single point of human dual control for this flow.
    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    @CircuitBreaker(requestVolumeThreshold = CB_VOLUME_THRESHOLD, failureRatio = CB_FAILURE_RATIO, delay = CB_DELAY_MS)
    fun postReversalWithResilience(request: LedgerPostJournalRequest): Uni<LedgerJournalEntryResponse> =
        ledgerClient.postJournal(request)

    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    @CircuitBreaker(requestVolumeThreshold = CB_VOLUME_THRESHOLD, failureRatio = CB_FAILURE_RATIO, delay = CB_DELAY_MS)
    fun postTypedWithResilience(key: String, body: LedgerBillingFeeRequest): Uni<LedgerJournalEntryResponse> =
        typedLedgerClient.charge(key, body).invoke { receipt -> verifyTypedReceipt(receipt, key) }

    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    @CircuitBreaker(requestVolumeThreshold = CB_VOLUME_THRESHOLD, failureRatio = CB_FAILURE_RATIO, delay = CB_DELAY_MS)
    fun reverseTypedWithResilience(original: UUID, key: String): Uni<LedgerJournalEntryResponse> =
        typedLedgerClient.reverse(original, key).invoke { receipt -> verifyTypedReceipt(receipt, key) }

    private fun verifyTypedReceipt(receipt: LedgerJournalEntryResponse, key: String) {
        check(receipt.transactionId == BillingJournalFactory.transactionId(key)) {
            "ledger fee receipt identity mismatch"
        }
        check(receipt.status == "POSTED") { "ledger did not confirm a posted fee journal" }
        check(receipt.origin?.kind == "BILLING_FEE" && receipt.origin.submitter == BILLING_PRINCIPAL) {
            "ledger did not confirm the authenticated billing origin"
        }
    }

    private companion object {
        const val BILLING_PRINCIPAL = "service-account-openbank-billing"

        // Resilience tuning — mirrors LedgerCallGuard (openbank-lending-service).
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 500L
        const val RETRY_JITTER_MS = 100L
        const val CALL_TIMEOUT_MS = 2000L
        const val CB_VOLUME_THRESHOLD = 5
        const val CB_FAILURE_RATIO = 0.5
        const val CB_DELAY_MS = 10000L
    }
}
