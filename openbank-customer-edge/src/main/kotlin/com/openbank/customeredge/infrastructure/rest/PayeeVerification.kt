// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.openbank.customeredge.domain.model.CustomerIdentity
import com.openbank.customeredge.infrastructure.audit.EdgeAuditPublisher
import com.openbank.customeredge.infrastructure.rest.EdgeJson.text
import io.micrometer.core.instrument.MeterRegistry
import jakarta.enterprise.context.ApplicationScoped
import jakarta.ws.rs.core.Response
import org.eclipse.microprofile.config.inject.ConfigProperty
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * What the bank can tell the payer about the payee (ADR-0171). [NOT_VERIFIABLE] and [UNAVAILABLE]
 * are both vop-service's `no_data`, split because the payer is told different things: "this
 * account's bank cannot be asked" (every foreign IBAN today) against "the check did not work now".
 * Neither is ever shown as [MATCH].
 */
internal enum class PayeeOutcome(val wire: String) {
    MATCH("match"),
    CLOSE_MATCH("close_match"),
    NO_MATCH("no_match"),
    NOT_VERIFIABLE("not_verifiable"),
    UNAVAILABLE("unavailable"),
}

/** The bank's own answer. [matchedName] is present for a close match only (ADR-0171 section 6). */
internal data class PayeeResult(val outcome: PayeeOutcome, val matchedName: String? = null) {
    /** The confirmation this result needs from the customer: its own name, or none for a match. */
    val requiredConfirmation: String? = outcome.wire.takeIf { outcome != PayeeOutcome.MATCH }

    fun asMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "outcome" to outcome.wire,
        "confirmationRequired" to (requiredConfirmation != null),
    ).apply { matchedName?.let { put("matchedName", it) } }
}

/** The instruction being verified, exactly as it will be sent to the rail. */
internal data class PayeeCheckRequest(
    val operation: String,
    val debtorAccountId: String,
    val creditorIban: String,
    val creditorName: String,
    val amount: String,
    val currency: String,
)

internal sealed interface PayeeDecision {
    /** The customer must see the result and confirm it. Nothing was spent and nothing was sent. */
    data class Refused(val response: Response) : PayeeDecision

    /**
     * The result the customer's authentication must cover. [linking] goes to sca-service's consume,
     * so a challenge signed over any other result, payee or amount cannot release the payment.
     */
    data class Bound(val result: PayeeResult, val linking: Map<String, String>) : PayeeDecision {
        /** Added to the SCA refusals: what to show, and what to raise the APPROVAL challenge over. */
        val body: Map<String, Any?> = mapOf(
            "payeeVerification" to result.asMap(),
            "scaLinking" to (mapOf("purpose" to "APPROVAL") + linking),
        )
        val payloadSha256: String get() = linking.getValue("payloadSha256")
    }
}

/**
 * Verification of Payee inside the SEPA and SEPA Instant flows (ADR-0171, Reg. (EU) 2024/886
 * Art. 5c, #15759).
 *
 * The bank asks vop-service itself on EVERY call, including the one that carries the challenge.
 * There is no field in which a client can state the result: it can only confirm one, and a
 * confirmation counts only when it names the result the bank has just obtained. So a "not
 * verifiable" confirmed a minute ago does not cover a "no match" now.
 *
 * The result is bound into the authentication: its hash, over the whole instruction, is the
 * `payloadSha256` the device signs and sca-service compares when the challenge is spent.
 *
 * It never blocks a payment for good (ADR-0171 section 3): any failure to get an answer is
 * [PayeeOutcome.UNAVAILABLE], which the customer may confirm like any other warning. Payee details
 * that vop-service cannot read at all are not a failure of the check; the customer corrects them.
 */
@ApplicationScoped
class PayeeVerification(
    private val upstream: UpstreamClient,
    private val audit: EdgeAuditPublisher,
    private val meters: MeterRegistry,
    @ConfigProperty(name = "openbank.edge.vop-service-url")
    private val vopServiceUrl: String,
    /** No Kotlin defaults: they would make Arc ignore the configuration (see [EdgeFeatures]). */
    @ConfigProperty(name = "openbank.edge.payee-verification.enforce", defaultValue = "false")
    private val enforce: Boolean,
    @ConfigProperty(name = "openbank.edge.payee-verification.timeout-ms", defaultValue = "4000")
    private val timeoutMs: Long,
) {

    /**
     * Null when the switch is off: the caller continues exactly as before. [proposal] is the
     * linking of an assistant proposal; its payload hash is folded into this one so that a single
     * signature covers both.
     */
    internal fun decide(
        customer: CustomerIdentity,
        payment: PayeeCheckRequest,
        confirmation: String?,
        proposal: Map<String, String>? = null,
    ): PayeeDecision? {
        if (!enforce) return null
        val result = verify(customer, payment) ?: return unreadablePayee(customer, payment)
        meters.counter(METRIC, "outcome", result.outcome.wire, "operation", payment.operation).increment()
        val hash = documentHash(customer, payment, result, proposal?.get("payloadSha256"))
        val bound = PayeeDecision.Bound(
            result,
            mapOf(
                "approvalRequestId" to (proposal?.get("approvalRequestId") ?: "$NAMESPACE:$hash"),
                "payloadSha256" to hash,
            ),
        )
        val confirmed = confirmation == result.requiredConfirmation
        // No payee name or IBAN here: outcome and hash are enough to show that the check ran, what
        // it said and whether the customer accepted it. The customer has not authenticated yet, so
        // this event never reads SUCCESS; the payment's own event reports the outcome with this hash.
        audit.emit(
            eventType = "CUSTOMER_PAYEE_VERIFICATION",
            partyId = customer.partyId.toString(),
            operation = payment.operation,
            result = if (confirmed) "PENDING_AUTHENTICATION" else "DENIED",
            details = mapOf(
                "payeeVerification" to result.outcome.wire,
                "confirmation" to if (confirmed) (confirmation ?: "not_required") else "missing",
                "payeeVerificationSha256" to hash,
            ),
        )
        if (confirmed) return bound
        return PayeeDecision.Refused(
            EdgeJson.error(
                Response.Status.CONFLICT.statusCode,
                "Payee verification needs the customer's decision",
                mapOf("code" to "PAYEE_CONFIRMATION_REQUIRED") + bound.body,
            ),
        )
    }

    /**
     * vop-service answers 400 only when the IBAN or the name itself is malformed. That is the
     * customer's to correct: it must not be offered as an "unavailable" they could confirm.
     */
    private fun unreadablePayee(customer: CustomerIdentity, payment: PayeeCheckRequest): PayeeDecision {
        meters.counter(METRIC, "outcome", INVALID_DETAILS, "operation", payment.operation).increment()
        audit.emit(
            eventType = "CUSTOMER_PAYEE_VERIFICATION",
            partyId = customer.partyId.toString(),
            operation = payment.operation,
            result = "DENIED",
            details = mapOf("payeeVerification" to INVALID_DETAILS),
        )
        return PayeeDecision.Refused(
            EdgeJson.error(
                Response.Status.BAD_REQUEST.statusCode,
                "The payee's account number or name is not valid",
                mapOf("code" to "PAYEE_DETAILS_INVALID"),
            ),
        )
    }

    /** Null when vop-service refused the payee details as malformed (400). */
    private fun verify(customer: CustomerIdentity, payment: PayeeCheckRequest): PayeeResult? {
        val answer = upstream.postWithin(
            "$vopServiceUrl/api/v1/vop/verify",
            customer.partyId.toString(),
            EdgeJson.mapper.writeValueAsString(
                mapOf("creditorIban" to payment.creditorIban, "creditorName" to payment.creditorName),
            ),
            timeoutMs,
        )
        return when (answer.status) {
            Response.Status.OK.statusCode -> parse(answer)
            Response.Status.BAD_REQUEST.statusCode -> null
            else -> PayeeResult(PayeeOutcome.UNAVAILABLE)
        }
    }

    companion object {
        const val METRIC = "openbank.edge.payee.verification"
        private const val INVALID_DETAILS = "invalid_details"
        private const val NAMESPACE = "payee-verification"
        private const val DOCUMENT_VERSION = "payee-verification.v1"

        /** Anything vop-service did not clearly say is [PayeeOutcome.UNAVAILABLE], never a match. */
        internal fun parse(answer: Response): PayeeResult {
            val body = EdgeJson.parse(answer) ?: return PayeeResult(PayeeOutcome.UNAVAILABLE)
            return when (body.text("status")) {
                "match" -> PayeeResult(PayeeOutcome.MATCH)
                "close_match" -> PayeeResult(PayeeOutcome.CLOSE_MATCH, body.text("matchedName"))
                "no_match" -> PayeeResult(PayeeOutcome.NO_MATCH)
                "no_data" -> PayeeResult(
                    if (body.text("reason") in NO_ANSWER_EXISTS) {
                        PayeeOutcome.NOT_VERIFIABLE
                    } else {
                        PayeeOutcome.UNAVAILABLE
                    },
                )
                else -> PayeeResult(PayeeOutcome.UNAVAILABLE)
            }
        }

        private val NO_ANSWER_EXISTS = setOf("no_scheme_connectivity", "account_not_found", "name_not_available")

        /**
         * SHA-256 over the instruction, the result and the confirmation. Every field is
         * length-prefixed, so two different instructions can never produce the same input.
         */
        internal fun documentHash(
            customer: CustomerIdentity,
            payment: PayeeCheckRequest,
            result: PayeeResult,
            proposalSha256: String?,
        ): String {
            val document = listOf(
                DOCUMENT_VERSION,
                payment.operation,
                customer.partyId.toString(),
                customer.human.toString(),
                payment.debtorAccountId.lowercase(),
                payment.creditorIban.replace(" ", "").uppercase(),
                payment.creditorName,
                requireNotNull(DecimalBounds.MONEY.parse(payment.amount)) { "amount is out of range" }
                    .stripTrailingZeros().toPlainString(),
                payment.currency.uppercase(),
                result.outcome.wire,
                result.matchedName.orEmpty(),
                result.requiredConfirmation.orEmpty(),
                proposalSha256.orEmpty(),
            ).joinToString("") { "${it.toByteArray(StandardCharsets.UTF_8).size}:$it" }
            return MessageDigest.getInstance("SHA-256").digest(document.toByteArray(StandardCharsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}
