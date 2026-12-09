// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import com.openbank.libs.domain.account.Iban
import com.openbank.libs.domain.error.Conflict
import com.openbank.libs.domain.error.ErrorCategory
import com.openbank.libs.domain.error.ErrorCode
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.time.OffsetDateTime
import java.util.Locale
import java.util.UUID

/**
 * ADR-0383 D6 — what a customer MCP client may do with a payment: PROPOSE it, never more.
 *
 * A proposal is an immutable record of exactly one payment instruction (payee, amount, currency,
 * reference, debtor account) that a connected MCP client asked the bank to put in front of the
 * customer. It moves no money. It is executed only after the customer approves it in the bank app
 * with full SCA whose dynamic linking covers the amount, the payee AND [payloadSha256], and only
 * through the existing customer payment initiation path, by the customer's own session.
 */
enum class PaymentProposalOperationType {
    /** A CZK credit transfer to a Czech account (domestic-payment rail). */
    DOMESTIC_PAYMENT,

    /** A EUR SEPA credit transfer (sepa-payment rail). */
    SEPA_PAYMENT,

    OWN_ACCOUNT_TRANSFER,
}

/**
 * The lifecycle. Every transition is one-way: [PENDING] is the only state anything can leave, and
 * [APPROVED] can only become [EXECUTED] or [EXECUTION_FAILED]. Nothing ever returns to [PENDING],
 * which is what makes a proposal one-shot.
 */
enum class PaymentProposalStatus {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED,
    EXECUTED,
    EXECUTION_FAILED,
    ;

    val isTerminal: Boolean get() = this != PENDING && this != APPROVED

    fun effectiveAt(expiresAt: OffsetDateTime, now: OffsetDateTime): PaymentProposalStatus =
        if (this == PENDING && !now.isBefore(expiresAt)) EXPIRED else this
}

sealed interface PaymentProposalInstruction {
    val operationType: PaymentProposalOperationType
    val debtorAccountId: UUID
    val amount: BigDecimal
    val currency: String

    val canonicalAmount: String get() = amount.setScale(2, RoundingMode.UNNECESSARY).toPlainString()

    fun sameInstructionAs(other: PaymentProposalInstruction): Boolean
}

/** The payment the proposal describes. Every field is fixed at creation (V35 trigger pins it). */
data class PaymentProposalPayload(
    override val operationType: PaymentProposalOperationType,
    override val debtorAccountId: UUID,
    val creditorIban: String,
    val creditorName: String,
    override val amount: BigDecimal,
    override val currency: String,
    val reference: String? = null,
) : PaymentProposalInstruction {
    init {
        require(Iban.hasCanonicalShape(creditorIban)) { "creditorIban must be an uppercase IBAN without spaces" }
        require(creditorName.isNotBlank() && creditorName.length <= MAX_NAME) {
            "creditorName must be 1..$MAX_NAME characters"
        }
        require(reference == null || (reference.isNotBlank() && reference.length <= MAX_REFERENCE)) {
            "reference must be 1..$MAX_REFERENCE characters when present"
        }
        requireSafeText(creditorName, "creditorName")
        reference?.let { requireSafeText(it, "reference") }
        require(amount.signum() > 0) { "amount must be positive" }
        require(amount.scale() <= 2) { "amount must have at most two fractional digits" }
        require(amount <= MAX_AMOUNT) { "amount exceeds the proposal ceiling" }
        when (operationType) {
            PaymentProposalOperationType.DOMESTIC_PAYMENT -> {
                require(currency == "CZK") { "a domestic payment proposal must be in CZK" }
                require(creditorIban.startsWith("CZ")) { "a domestic payment proposal needs a Czech creditor IBAN" }
            }

            PaymentProposalOperationType.SEPA_PAYMENT ->
                require(currency == "EUR") { "a SEPA payment proposal must be in EUR" }

            PaymentProposalOperationType.OWN_ACCOUNT_TRANSFER ->
                throw IllegalArgumentException("an own-account transfer requires its own instruction type")
        }
    }

    /**
     * ADR-0383 D6 deduplication: the SAME instruction in every field (rail, debtor, payee, name,
     * amount, currency, reference). A proposal that differs only in its reference or payee name is
     * a different instruction and is never folded into one the customer may already have reviewed.
     */
    override fun sameInstructionAs(other: PaymentProposalInstruction): Boolean = other is PaymentProposalPayload &&
        operationType == other.operationType &&
        debtorAccountId == other.debtorAccountId &&
        creditorIban == other.creditorIban &&
        creditorName == other.creditorName &&
        amount.compareTo(other.amount) == 0 &&
        currency == other.currency &&
        reference == other.reference

    companion object {
        const val MAX_NAME = 70
        const val MAX_REFERENCE = 140
        val MAX_AMOUNT: BigDecimal = BigDecimal("1000000.00")

        /**
         * ADR-0383 D7: model-composed free text is length-capped and may carry no control
         * characters and no link/image markup, because the app renders it next to a payment the
         * customer is about to sign. Refused, not stripped: a silently rewritten reference is a
         * different payment from the one the model described.
         */
        // Unicode categories, not ASCII \p{Cntrl}: Cc (controls), Cf (format: bidi overrides such as
        // U+202E, zero-width U+200B/U+200D, U+FEFF) and Zl/Zp (U+2028/U+2029) can make a payee name
        // render as a different one on the approval screen.
        // Also Cs (an unpaired surrogate - refused, never silently re-encoded as '?'), Co (private
        // use) and Cn (unassigned): none renders as what the customer is meant to read.
        private val UNSAFE = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}\\p{Co}\\p{Cn}<>\\[\\]`]|://")

        /** NFC so visually identical names compare and hash identically; callers normalise first. */
        fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFC)

        private fun requireSafeText(value: String, field: String) {
            require(Normalizer.isNormalized(value, Normalizer.Form.NFC)) { "$field must be NFC-normalised" }
            require(!UNSAFE.containsMatchIn(value)) { "$field contains control, format or markup characters" }
        }
    }
}

@Suppress("TooManyFunctions") // the lifecycle transitions are the aggregate's whole API
data class PaymentProposal(
    val id: UUID,
    val partyId: UUID,
    val grantId: UUID,
    val mcpClientId: String,
    val payload: PaymentProposalInstruction,
    val payloadSha256: String,
    val status: PaymentProposalStatus,
    val createdAt: OffsetDateTime,
    val expiresAt: OffsetDateTime,
    val revision: Long = 0,
    val decidedAt: OffsetDateTime? = null,
    val executedPaymentId: UUID? = null,
    val synthetic: Boolean? = null,
    val fraudEvidence: ProposalFraudEvidence? = null,
) {
    init {
        require(expiresAt.isAfter(createdAt)) { "proposal expiry must be after creation" }
        require(payloadSha256 == canonicalSha256(id, partyId, payload)) {
            "payloadSha256 does not describe this proposal's payload"
        }
    }

    /** The status a reader must see: a PENDING proposal past its expiry is EXPIRED, persisted or not. */
    fun effectiveStatus(now: OffsetDateTime): PaymentProposalStatus = status.effectiveAt(expiresAt, now)

    fun isOpen(now: OffsetDateTime): Boolean = effectiveStatus(now) == PaymentProposalStatus.PENDING

    /**
     * The customer's SCA-backed approval. The caller re-supplies the hash the app rendered and the
     * device signed; it must equal the stored one, so an approval can only ever release the exact
     * bytes the customer saw. Refused unless still PENDING and unexpired — a second approval, or a
     * replay of the first, finds APPROVED (or later) and is refused.
     */
    fun approve(suppliedSha256: String, now: OffsetDateTime): PaymentProposal {
        requireApprovable(suppliedSha256, now)
        return transition(PaymentProposalStatus.APPROVED, now)
    }

    /** Side-effect-free precheck before an outbound fraud call can receive proposal details. */
    fun requireApprovable(suppliedSha256: String, now: OffsetDateTime) {
        requireHash(suppliedSha256)
        requireOpen(now)
    }

    /**
     * A retry of the edge's approval after the payment failed downstream: still APPROVED with no
     * executed payment, same hash, unexpired. Returns this unchanged (no new state), so the edge may
     * spend a FRESH SCA challenge and retry the payment under the proposal-id idempotency key —
     * which can never pay twice. After EXECUTED it is refused like any other second approval.
     */
    fun confirmRetry(suppliedSha256: String, now: OffsetDateTime): PaymentProposal {
        requireHash(suppliedSha256)
        requireStatus(PaymentProposalStatus.APPROVED)
        if (executedPaymentId != null || !now.isBefore(expiresAt)) {
            throw PaymentProposalStateException("proposal $id can no longer be retried")
        }
        return this
    }

    fun reject(now: OffsetDateTime): PaymentProposal {
        requireOpen(now)
        return transition(PaymentProposalStatus.REJECTED, now)
    }

    fun expire(now: OffsetDateTime): PaymentProposal {
        if (status != PaymentProposalStatus.PENDING || now.isBefore(expiresAt)) {
            throw PaymentProposalStateException("proposal $id is not due to expire")
        }
        return transition(PaymentProposalStatus.EXPIRED, now)
    }

    /** Execution is recorded against the SAME hash: the instruction that ran is the one approved. */
    fun recordExecuted(suppliedSha256: String, paymentId: UUID, now: OffsetDateTime): PaymentProposal {
        requireHash(suppliedSha256)
        requireStatus(PaymentProposalStatus.APPROVED)
        return transition(PaymentProposalStatus.EXECUTED, now).copy(executedPaymentId = paymentId)
    }

    fun recordExecutionFailed(suppliedSha256: String, now: OffsetDateTime): PaymentProposal {
        requireHash(suppliedSha256)
        requireStatus(PaymentProposalStatus.APPROVED)
        return transition(PaymentProposalStatus.EXECUTION_FAILED, now)
    }

    private fun requireHash(suppliedSha256: String) {
        if (!MessageDigest.isEqual(
                suppliedSha256.lowercase(Locale.ROOT).toByteArray(StandardCharsets.US_ASCII),
                payloadSha256.toByteArray(StandardCharsets.US_ASCII),
            )
        ) {
            throw PaymentProposalHashMismatchException(id)
        }
    }

    private fun requireOpen(now: OffsetDateTime) {
        val effective = effectiveStatus(now)
        if (effective != PaymentProposalStatus.PENDING) {
            throw PaymentProposalStateException("proposal $id is $effective, not PENDING")
        }
    }

    private fun requireStatus(expected: PaymentProposalStatus) {
        if (status != expected) throw PaymentProposalStateException("proposal $id is $status, not $expected")
    }

    private fun transition(next: PaymentProposalStatus, now: OffsetDateTime) =
        copy(status = next, decidedAt = decidedAt ?: now, revision = Math.addExact(revision, 1))

    companion object {
        const val APPROVAL_REQUEST_PREFIX = "mcp-proposal:"
        private const val DOMAIN = "openbank.payment-proposal.v1"

        /**
         * The canonical bytes a proposal is identified by. One field per line in a fixed order,
         * prefixed by a domain-separation tag; [PaymentProposalPayload] refuses control characters,
         * so no value can forge a line break. The proposal id and party are inside the hash, so a
         * signature over one proposal can never match another, even for an identical payment.
         *
         * customer-edge recomputes this exact function before it spends a challenge; the test
         * vector in PaymentProposalTest is shared with it (CustomerProposalHashTest) so the two
         * implementations cannot drift apart unnoticed.
         */
        fun canonicalForm(id: UUID, partyId: UUID, payload: PaymentProposalPayload): String = buildString {
            append(DOMAIN).append('\n')
            append("proposalId=").append(id).append('\n')
            append("partyId=").append(partyId).append('\n')
            append("operationType=").append(payload.operationType.name).append('\n')
            append("debtorAccountId=").append(payload.debtorAccountId).append('\n')
            append("creditorIban=").append(payload.creditorIban).append('\n')
            append("creditorName=").append(payload.creditorName).append('\n')
            append("amount=").append(payload.canonicalAmount).append('\n')
            append("currency=").append(payload.currency).append('\n')
            append("reference=").append(payload.reference.orEmpty()).append('\n')
        }

        fun canonicalSha256(id: UUID, partyId: UUID, payload: PaymentProposalInstruction): String = when (payload) {
            is PaymentProposalPayload -> proposalSha256(canonicalForm(id, partyId, payload))
            is OwnAccountTransferProposalPayload -> payload.canonicalSha256(id, partyId)
        }

        fun approvalRequestId(id: UUID): String = APPROVAL_REQUEST_PREFIX + id
    }
}

class PaymentProposalStateException(message: String) : RuntimeException(message)

/** Closed reason for a proposal refused because its MCP client is suspended (ADR-0384 D4). */
enum class PaymentProposalErrorCode(override val category: ErrorCategory, override val title: String) : ErrorCode {
    CLIENT_SUSPENDED(ErrorCategory.CONFLICT, "The assistant that created this proposal is suspended by the bank"),
    ;

    override val code: String get() = name
}

/** ADR-0384 D4: a hosted create or status read on a suspended client's connection. */
class HostedConnectionClientSuspendedException(connection: UUID) :
    Conflict(
        clientMessage = "this assistant is suspended by the bank",
        errorCode = PaymentProposalErrorCode.CLIENT_SUSPENDED,
        internalDetail = "hosted connection $connection refused: its MCP client is suspended",
    )

/**
 * The bank's kill switch is engaged for the client that created this proposal: no approval, retry or
 * execution record may move it while the suspension holds. Nothing about the proposal changes, so
 * lifting the suspension restores exactly the prior state. 409 with code CLIENT_SUSPENDED (ADR-0326).
 */
class PaymentProposalClientSuspendedException(id: UUID) :
    Conflict(
        clientMessage = "the assistant that created this proposal is suspended by the bank",
        errorCode = PaymentProposalErrorCode.CLIENT_SUSPENDED,
        internalDetail = "proposal $id refused: its MCP client is suspended",
    )

class PaymentProposalHashMismatchException(id: UUID) : RuntimeException("payloadSha256 does not match proposal $id")

class PaymentProposalNotFoundException : RuntimeException("payment proposal not found")

class PaymentProposalLimitException(message: String) : RuntimeException(message)

/** No ACTIVE MCP_CLIENT grant for (party, client, key) carries propose-payment over this account. */
class PaymentProposalNotPermittedException(message: String) : RuntimeException(message)

internal fun proposalSha256(canonical: String): String = MessageDigest.getInstance("SHA-256")
    .digest(canonical.toByteArray(StandardCharsets.UTF_8))
    .joinToString("") { "%02x".format(it) }

/**
 * Who caused a proposal state change, for its audit record (ADR-0401 D5). Every status-changing
 * repository write takes one, so no transition can be recorded with a guessed actor.
 */
sealed interface ProposalActor {
    /** The customer deciding their own proposal (approve / reject), from the authenticated caller. */
    data class Customer(val partyId: UUID) : ProposalActor

    /** The MCP client that created the proposal under its grant. */
    data class McpClient(val clientId: String) : ProposalActor

    /** delegation-service itself: expiry, grant-driven rejection, recorded execution outcomes. */
    data object System : ProposalActor
}
