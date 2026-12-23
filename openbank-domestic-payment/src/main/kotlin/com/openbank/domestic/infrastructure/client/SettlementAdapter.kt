// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.domestic.infrastructure.client

import com.openbank.clients.transaction.TransactionCallOutcome
import com.openbank.clients.transaction.TransactionClient
import com.openbank.clients.transaction.TransactionCompletionFailure
import com.openbank.clients.transaction.TransactionCompletionUncertainException
import com.openbank.clients.transaction.TransactionHttpException
import com.openbank.clients.transaction.model.InitiateTransactionRequest
import com.openbank.clients.transaction.model.TransactionResponse
import com.openbank.domestic.application.port.out.AccountIdLookup
import com.openbank.domestic.application.port.out.AccountLookupPort
import com.openbank.domestic.application.port.out.SettlementOutcome
import com.openbank.domestic.application.port.out.SettlementPort
import com.openbank.domestic.application.port.out.SettlementRefusedException
import com.openbank.domestic.application.port.out.SettlementUnavailableException
import com.openbank.domestic.application.usecase.CzechDomesticIban
import com.openbank.domestic.domain.model.DomesticPayment
import io.micrometer.core.instrument.MeterRegistry
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import org.eclipse.microprofile.faulttolerance.Retry
import org.eclipse.microprofile.faulttolerance.Timeout
import org.eclipse.microprofile.rest.client.inject.RestClient
import org.jboss.logging.Logger
import java.time.Clock
import java.time.LocalDate
import java.util.UUID

/**
 * Books the debit leg in transaction-service once the Czech CERTIS scheme returns ACSC (ADR-0108), through
 * the shared [TransactionClient] facade (ADR-0319), the only place that interprets the HTTP answer.
 *
 * Settlement is confirmed ONLY by HTTP 201 carrying a COMPLETED transaction (the facade throws on anything
 * else) whose type, accounts, amount, currency, rail and instruction type match the request (#13217).
 * Every other answer throws [SettlementUnavailableException]; the activity rethrows it, Temporal retries,
 * and the payment stays SENT_TO_CLEARING:
 *  - 409 is a concurrent-state conflict on the provider, never proof of an earlier booking (#13225);
 *    transaction-service replays a repeated key as 201 with the existing transaction, so the payment-scoped
 *    `domestic-settlement-<paymentId>` key is what keeps every retry from booking twice;
 *  - an unreadable or non-final 2xx is completion-UNCERTAIN and retried under that same key.
 *
 * An in-house transfer is booked two-sided or not at all (#19345): until account-service names the payee's
 * account, no booking is requested, because the key above would make a one-sided booking permanent.
 *
 * The bearer comes from the named `m2m` oidc-client filter on [TransactionServiceClient] (#13224).
 */
@ApplicationScoped
class SettlementAdapter(
    @RestClient private val client: TransactionServiceClient,
    private val accountLookup: AccountLookupPort,
    private val clock: Clock,
    registry: MeterRegistry,
) : SettlementPort {

    @Inject
    lateinit var self: SettlementAdapter

    private val log = Logger.getLogger(SettlementAdapter::class.java)
    private val transactions = TransactionClient(client)
    private val unsettledCounters = UNSETTLED_OUTCOMES.associateWith { outcome ->
        registry.counter(UNSETTLED_METRIC, "rail", UNSETTLED_RAIL, "outcome", outcome)
    }

    @Suppress("TooGenericExceptionCaught")
    override suspend fun settle(payment: DomesticPayment): SettlementOutcome = try {
        self.settleWithResilience(payment)
    } catch (ex: CancellationException) {
        throw ex
    } catch (ex: SettlementUnavailableException) {
        throw ex
    } catch (ex: SettlementRefusedException) {
        throw ex
    } catch (ex: Exception) {
        throw SettlementUnavailableException(
            "settlement attempt failed (${ex.javaClass.simpleName}) for payment ${payment.id}",
            ex,
        )
    }

    @Retry(
        maxRetries = 2,
        delay = 300,
        jitter = 150,
        retryOn = [Exception::class],
        abortOn = [
            SettlementUnavailableException::class,
            SettlementRefusedException::class,
            CancellationException::class,
        ],
    )
    @Timeout(SETTLE_TIMEOUT_MS)
    open suspend fun settleWithResilience(payment: DomesticPayment): SettlementOutcome {
        // transaction-service rejects an amount whose scale exceeds the currency's fraction digits.
        // payment.amount is a kernel Money (#11604), built at the inbound boundary without rounding,
        // so it is already at exactly the currency's minor-unit scale (123.000000 in the column reads
        // back as 123.00). The previous setScale(LEDGER_POSTING) here was a no-op for every amount
        // Money can hold and silently rounded the sub-minor-unit amounts the boundary now refuses.
        val settlementAmount = payment.amount.amount

        // Credit leg: for an in-house transfer (payer + payee both at our bank) resolve the payee's
        // internal accountId and send it as targetAccountId, so transaction-service books a two-sided
        // journal (debit payer + CREDIT payee) and the payee actually receives the money. Without it
        // the debit only lands in the bank cash-clearing suspense and the payee is never credited.
        // External transfers keep a null target (the money genuinely leaves the bank).
        val targetAccountId = resolveInternalCreditorAccountId(payment)

        val request = InitiateTransactionRequest(
            idempotencyKey = "domestic-settlement-${payment.id}",
            type = "DEBIT",
            sourceAccountId = payment.debtorAccountId,
            targetAccountId = targetAccountId,
            amount = settlementAmount,
            currencyCode = payment.currency,
            description = buildDescription(payment),
            valueDate = LocalDate.now(clock),
            rail = "DOMESTIC",
            instructionType = "ONE_OFF",
        )
        val txId = confirm(payment, request, initiate(request))
        log.infof("Settlement booked for payment %s → transactionId=%s", payment.id, txId)
        return SettlementOutcome(settled = true, transactionId = txId)
    }

    /** Count one unsuccessful provider call, inside each resilience attempt, never again in [settle]. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun initiate(request: InitiateTransactionRequest): TransactionCallOutcome<TransactionResponse> =
        try {
            transactions.initiate(request).awaitSuspending()
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            val outcome = when (ex) {
                // FAILED includes a replayed FAILED response, not proof this request was a replay.
                is TransactionCompletionUncertainException ->
                    if (ex.completionFailure == TransactionCompletionFailure.FAILED) {
                        FAILED_REPLAY
                    } else {
                        UNEXPECTED_STATUS
                    }
                is TransactionHttpException -> UNEXPECTED_STATUS
                else -> TRANSPORT_ERROR
            }
            recordUnsettled(outcome)
            throw ex
        }

    private fun recordUnsettled(outcome: String) {
        unsettledCounters.getValue(outcome).increment()
    }

    private fun refuse(outcome: String, message: String, cause: Throwable? = null): Nothing {
        recordUnsettled(outcome)
        throw SettlementUnavailableException(message, cause)
    }

    /**
     * The response-vs-request binding sepa-instant's `SettlementAdapter` applies (#13217). Messages name only
     * the reason, never body content (it may carry customer data).
     */
    @Suppress("ThrowsCount", "CyclomaticComplexMethod")
    private fun confirm(
        payment: DomesticPayment,
        request: InitiateTransactionRequest,
        outcome: TransactionCallOutcome<TransactionResponse>,
    ): UUID {
        val booked = when (outcome) {
            is TransactionCallOutcome.HttpSuccess -> outcome
            TransactionCallOutcome.Conflict -> refuse(
                CONFLICT,
                "transaction-service returned HTTP $HTTP_CONFLICT (a concurrent-state conflict, not a booking) " +
                    "for payment ${payment.id}",
            )
            is TransactionCallOutcome.Rejected -> {
                if (outcome.status == HTTP_UNPROCESSABLE &&
                    outcome.problem?.contains(TARGET_NOT_CREDITABLE) == true
                ) {
                    throw SettlementRefusedException(
                        "transaction-service refused the credit for payment ${payment.id}",
                    )
                }
                refuse(
                    UNEXPECTED_STATUS,
                    "transaction-service returned HTTP ${outcome.status} for payment ${payment.id}",
                )
            }
        }
        if (booked.status != HTTP_CREATED) {
            refuse(
                UNEXPECTED_STATUS,
                "transaction-service returned HTTP ${booked.status} for payment ${payment.id}",
            )
        }
        val tx = booked.body
            ?: refuse(UNEXPECTED_STATUS, "Settlement response has no transaction", booked.bodyError)
        val id = tx.id ?: refuse(MISMATCH, "Settlement response has no transaction id")
        val amount = tx.amount ?: refuse(MISMATCH, "Settlement response has no numeric amount")
        // valueDate is deliberately not compared: the provider resolves it to a business day. The target account
        // is compared only when one was requested; a debit-only booking's counter-leg is the provider's choice.
        val matchesRequest = tx.status == CONFIRMED_STATUS &&
            tx.type == request.type &&
            tx.sourceAccountId == request.sourceAccountId &&
            (request.targetAccountId == null || tx.targetAccountId == request.targetAccountId) &&
            amount.compareTo(request.amount) == 0 &&
            tx.currencyCode == request.currencyCode &&
            tx.rail == request.rail &&
            tx.instructionType == request.instructionType
        if (!matchesRequest) {
            refuse(MISMATCH, "Settlement response does not match payment ${payment.id}")
        }
        return id
    }

    /**
     * The payee's account id for an in-house transfer (OWN_ACCOUNTS / INTERNAL_CLIENT); null only for an
     * external transfer, where the money leaves the bank. An in-house payee that is not resolved refuses
     * BEFORE the booking request. The refusal aborts the in-process [Retry]; the activity's own retry
     * policy asks again, so an outage only delays the payment. A refusal speaks for its own attempt only:
     * an earlier one may have booked under the same key, so it never claims that nothing is booked.
     * `submitScheme` rejects a payee that does not exist before anything is sent; this is the backstop for
     * an account that disappears in between, or that could not be looked up then.
     */
    private suspend fun resolveInternalCreditorAccountId(payment: DomesticPayment): UUID? {
        if (!payment.transferScope.isInHouse) return null
        val iban = toCzIban(payment.creditorAccountNumber, payment.creditorBankCode)
            ?: refuse(
                PAYEE_UNRESOLVED,
                "In-house payment ${payment.id}: the payee's coordinates denote no issuable account; " +
                    NO_BOOKING_REQUESTED,
            )
        return when (val payee = accountLookup.findAccountIdByIban(iban)) {
            is AccountIdLookup.Found -> payee.accountId

            AccountIdLookup.NotFound -> refuse(
                PAYEE_UNRESOLVED,
                "In-house payment ${payment.id}: the payee's account does not exist; $NO_BOOKING_REQUESTED",
            )

            AccountIdLookup.Unavailable -> refuse(
                PAYEE_LOOKUP_UNAVAILABLE,
                "In-house payment ${payment.id}: account-service did not resolve the payee; $NO_BOOKING_REQUESTED",
            )
        }
    }

    /**
     * Canonical CZ IBAN for the creditor via the service's one builder ([CzechDomesticIban], #16772):
     * prefix and base each in their own BBAN slot, national mod-11 checked; an existing CZ IBAN is
     * accepted as-is when valid. Null when the coordinates denote no issuable account.
     */
    private fun toCzIban(accountNumber: String, bankCode: String): String? =
        CzechDomesticIban.canonical(accountNumber, bankCode)

    private fun buildDescription(payment: DomesticPayment): String {
        val info = payment.messageForPayee
            ?: listOfNotNull(
                payment.variableSymbol?.let { "VS:$it" },
                payment.specificSymbol?.let { "SS:$it" },
                payment.constantSymbol?.let { "KS:$it" },
            ).joinToString(" ").ifBlank { payment.endToEndId }
            ?: payment.id.toString()
        // CERTIS is the ČNB interbank clearing scheme — an in-house transfer never traverses it,
        // so labelling it "CERTIS" is factually wrong. Only interbank transfers carry that prefix.
        val scheme = if (payment.transferScope.isInHouse) "Interní převod" else "CERTIS"
        return "$scheme $info".take(MAX_DESCRIPTION)
    }

    private companion object {
        const val UNSETTLED_METRIC = "openbank.payment.unsettled"
        const val UNSETTLED_RAIL = "DOMESTIC_CZK"
        const val MISMATCH = "mismatch"
        const val FAILED_REPLAY = "failed-replay"
        const val CONFLICT = "conflict"
        const val UNEXPECTED_STATUS = "unexpected-status"
        const val TRANSPORT_ERROR = "transport-error"
        const val NO_BOOKING_REQUESTED = "this attempt requested no booking"
        const val PAYEE_UNRESOLVED = "payee-unresolved"
        const val PAYEE_LOOKUP_UNAVAILABLE = "payee-lookup-unavailable"
        val UNSETTLED_OUTCOMES = setOf(
            MISMATCH,
            FAILED_REPLAY,
            CONFLICT,
            UNEXPECTED_STATUS,
            TRANSPORT_ERROR,
            PAYEE_UNRESOLVED,
            PAYEE_LOOKUP_UNAVAILABLE,
        )
        const val HTTP_CREATED = 201
        const val HTTP_CONFLICT = 409
        const val HTTP_UNPROCESSABLE = 422
        const val TARGET_NOT_CREDITABLE = "TARGET_ACCOUNT_NOT_CREDITABLE"
        const val CONFIRMED_STATUS = "COMPLETED"
        const val MAX_DESCRIPTION = 140
        const val SETTLE_TIMEOUT_MS = 8_000L
    }
}
