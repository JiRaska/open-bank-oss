// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.lending.infrastructure.client

import com.openbank.lending.application.port.out.BorrowerCreditPort
import com.openbank.lending.application.port.out.BorrowerDebitOutcome
import com.openbank.libs.domain.money.Money
import com.openbank.libs.web.SyntheticTaintClientFilter
import io.quarkus.arc.properties.IfBuildProperty
import io.quarkus.oidc.client.filter.OidcClientFilter
import io.smallrye.mutiny.Uni
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.Produces
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.MediaType
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.annotation.RegisterProvider
import org.eclipse.microprofile.rest.client.inject.RegisterRestClient
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Credits or debits the borrower's own account against transaction-service — the customer-facing
 * half of a disbursement / cooling-off unwind that the loan book's own ledger journal
 * ([com.openbank.lending.infrastructure.client.LendingJournalFactory]) never touches, because that
 * journal's two legs (Loans Receivable, Funding Clearing) are both internal GL accounts.
 *
 * `rail` is deliberately omitted: the credit/debit carries `targetAccountId`/`sourceAccountId`
 * pointing at the borrower's own account, which is exactly the signal
 * `com.openbank.libs.domain.payment.SettlementScope` reads as "stays in the bank" — the same-day
 * booking a loan disbursement needs, with no scheme or clearing calendar involved.
 */
@RegisterRestClient(configKey = "transaction-service")
@RegisterProvider(SyntheticTaintClientFilter::class)
// #10486: this client's bearer is minted by the NAMED oidc-client `m2m` - Keycloak client
// `openbank-lending` (ROLE_API only) - never the shared `openbank-services` default client.
@OidcClientFilter("m2m")
@Path("/api/v1/transactions")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
interface TransactionServiceRestClient {
    @POST
    fun initiate(request: InitiateTransactionBody): Uni<TransactionAck>
}

data class InitiateTransactionBody(
    val idempotencyKey: String,
    val type: String,
    val sourceAccountId: UUID? = null,
    val targetAccountId: UUID? = null,
    val amount: java.math.BigDecimal,
    val currencyCode: String,
    val description: String,
    val valueDate: String,
)

data class TransactionAck(
    val id: UUID,
    val status: String,
    val type: String? = null,
    val sourceAccountId: UUID? = null,
    val targetAccountId: UUID? = null,
    val amount: java.math.BigDecimal? = null,
    val currencyCode: String? = null,
)

// Same alternative priority as RestLedgerPostingAdapter (this module).
private const val REST_ADAPTER_PRIORITY = 100

// `@Unremovable` because a test asserts this bean's PRESENCE (LedgerAdapterBindingIT, #6057).
// The test-scope `@Priority(200)` stubs outrank it, which makes it unused, and ArC would then
// remove it for a reason unrelated to the build-time gate under test — the assertion would fail
// against correct code. No effect in production, where nothing outranks it. `@IfBuildProperty`
// still disables it outright when the backend is not selected, so the negative case is unaffected.
@io.quarkus.arc.Unremovable
@ApplicationScoped
@Alternative
@Priority(REST_ADAPTER_PRIORITY)
@IfBuildProperty(name = "lending.borrower-credit.backend", stringValue = "rest")
class BorrowerCreditClient(
    @org.eclipse.microprofile.rest.client.inject.RestClient private val client: TransactionServiceRestClient,
    private val clock: Clock,
) : BorrowerCreditPort {

    // idempotencyKey is the loan/disbursement reference, so a retried credit collapses to the one
    // that already landed rather than paying the borrower twice.
    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    override fun credit(reference: String, borrowerAccountId: UUID, amount: Money): Uni<Unit> =
        creditOn(reference, borrowerAccountId, amount, LocalDate.now(clock))

    override fun creditOn(reference: String, borrowerAccountId: UUID, amount: Money, valueDate: LocalDate): Uni<Unit> =
        post(
            reference,
            type = "CREDIT",
            targetAccountId = borrowerAccountId,
            sourceAccountId = null,
            amount = amount,
            description = "Loan disbursement",
            valueDate = valueDate,
        ).map { acknowledgement ->
            // Same-key replays return the persisted transaction, which can still be pending.
            check(acknowledgement.status == COMPLETED_TRANSACTION_STATUS) { "Borrower credit is not confirmed" }
        }

    @Retry(maxRetries = MAX_RETRIES, delay = RETRY_DELAY_MS, jitter = RETRY_JITTER_MS)
    @Timeout(CALL_TIMEOUT_MS)
    override fun debit(reference: String, borrowerAccountId: UUID, amount: Money, description: String): Uni<Unit> =
        post(
            reference,
            type = "DEBIT",
            targetAccountId = null,
            sourceAccountId = borrowerAccountId,
            amount = amount,
            description = description,
        ).map { }

    // transaction-service answers a known key with the transaction it stored, whatever its status and
    // with 201: a debit that failed for lack of funds is told from a booked one only by that status.
    //
    // Only 400 and 404 mean "nothing stored". It checks the key first and answers a stored one with 201;
    // 400 is malformed or invalid input and 404 an unknown account, both raised before it saves. All
    // else stays unknown: 409 says the key IS stored, 422 covers every illegal state and can be raised
    // after the save, and 401, 403, 408 and 429 come before the key is looked at.
    //
    // The timeout is NOT above the payment workflow's worst case, because there is no usable one: the service
    // answers when the workflow ends, a refused hold (missing cover) is retried for more than six seconds
    // first, and one activity may take ten minutes. The call then fails here, the repayment stays PENDING,
    // and the next request under the same reference gets the stored outcome.
    //
    // No @Retry: a rejection of the second request would hide that the first one may have landed.
    @Timeout(CALL_TIMEOUT_MS)
    override fun debitOn(
        reference: String,
        borrowerAccountId: UUID,
        amount: Money,
        description: String,
        valueDate: LocalDate,
    ): Uni<BorrowerDebitOutcome> = post(
        reference,
        type = "DEBIT",
        targetAccountId = null,
        sourceAccountId = borrowerAccountId,
        amount = amount,
        description = description,
        valueDate = valueDate,
    ).map { acknowledgement ->
        when (acknowledgement.status) {
            COMPLETED_TRANSACTION_STATUS -> BorrowerDebitOutcome.CONFIRMED
            FAILED_TRANSACTION_STATUS -> BorrowerDebitOutcome.REFUSED
            else -> error("Borrower debit is not confirmed")
        }
    }.onFailure { it is WebApplicationException && it.response?.status in NOTHING_STORED }
        .recoverWithItem(BorrowerDebitOutcome.REJECTED)

    private fun post(
        reference: String,
        type: String,
        sourceAccountId: UUID?,
        targetAccountId: UUID?,
        amount: Money,
        description: String,
        valueDate: LocalDate = LocalDate.now(clock),
    ): Uni<TransactionAck> {
        val request = InitiateTransactionBody(
            idempotencyKey = reference,
            type = type,
            sourceAccountId = sourceAccountId,
            targetAccountId = targetAccountId,
            amount = amount.amount,
            currencyCode = amount.currency.code,
            description = description,
            valueDate = valueDate.toString(),
        )
        // A known key is answered with the transaction stored under it: completed proves this movement
        // only if it is this movement. Otherwise the outcome stays unknown and nothing is booked on it.
        return client.initiate(request).invoke { answer ->
            check(answer.status != COMPLETED_TRANSACTION_STATUS || answer.isFor(request)) {
                "Transaction stored under this reference does not match the request"
            }
        }
    }

    private fun TransactionAck.isFor(request: InitiateTransactionBody): Boolean = type == request.type &&
        sourceAccountId == request.sourceAccountId &&
        targetAccountId == request.targetAccountId &&
        currencyCode == request.currencyCode &&
        amount?.compareTo(request.amount) == 0

    private companion object {
        const val COMPLETED_TRANSACTION_STATUS = "COMPLETED"
        const val FAILED_TRANSACTION_STATUS = "FAILED"
        val NOTHING_STORED = setOf(400, 404)
        const val MAX_RETRIES = 3
        const val RETRY_DELAY_MS = 500L
        const val RETRY_JITTER_MS = 100L
        const val CALL_TIMEOUT_MS = 3000L
    }
}
