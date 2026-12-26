// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.customeredge.infrastructure.rest

import com.fasterxml.jackson.databind.ObjectMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Normalizer
import java.time.OffsetDateTime
import java.util.UUID

/**
 * ADR-0383 D6 — a payment proposal as delegation-service returned it, re-verified HERE before any
 * SCA challenge is spent. The edge never trusts the store's hash alone: it recomputes the
 * canonical SHA-256 from the returned instruction (the same function as delegation-service's
 * `PaymentProposal.canonicalSha256`; the shared test vector in CustomerMcpProposalTest pins it),
 * so a store bug or a tampered response cannot make the device sign one thing while another runs.
 */
internal data class CustomerMcpProposal(
    val id: UUID,
    val partyId: UUID,
    val status: String,
    val mcpClientId: String,
    val operationType: String,
    val debtorAccountId: UUID,
    val creditorIban: String,
    val creditorName: String,
    val amount: String,
    val currency: String,
    val reference: String?,
    val payloadSha256: String,
    val approvalRequestId: String,
    val expiresAt: OffsetDateTime,
    val executedPaymentId: String? = null,
    val destinationAccountId: UUID? = null,
) {
    /**
     * Null when [customerParty] may approve this proposal now with [suppliedHash]; else a refusal
     * code. PENDING is approvable; APPROVED with no payment yet is a RETRY of a payment that failed
     * after approval (a fresh SCA is still required, and the proposal-id idempotency key means it
     * can never pay twice). Expiry is checked HERE against the bank's clock, not left to a sweep.
     */
    fun refusalFor(customerParty: UUID, suppliedHash: String, now: OffsetDateTime): String? = when {
        partyId != customerParty -> "PROPOSAL_NOT_FOUND"
        !(status == "PENDING" || (status == "APPROVED" && executedPaymentId == null)) -> "PROPOSAL_NOT_PENDING"
        !now.isBefore(expiresAt) -> "PROPOSAL_EXPIRED"
        approvalRequestId != APPROVAL_PREFIX + id -> "PROPOSAL_MALFORMED"
        !validDestination() -> "PROPOSAL_MALFORMED"
        runCatching { canonicalSha256() }.getOrNull() != payloadSha256 -> "PROPOSAL_HASH_INVALID"
        !MessageDigest.isEqual(suppliedHash.toByteArray(), payloadSha256.toByteArray()) -> "PROPOSAL_HASH_MISMATCH"
        else -> null
    }

    private fun validDestination(): Boolean = when (operationType) {
        OWN_ACCOUNT_TRANSFER ->
            destinationAccountId != null &&
                destinationAccountId != debtorAccountId &&
                creditorIban.isEmpty() &&
                creditorName.isEmpty() &&
                reference == null &&
                (currency == "CZK" || currency == "EUR")
        "DOMESTIC_PAYMENT", "SEPA_PAYMENT" ->
            destinationAccountId == null &&
                creditorName.isNotBlank() &&
                safeText(creditorName) &&
                (reference == null || safeText(reference))
        else -> false
    }

    fun canonicalSha256(): String {
        if (operationType != OWN_ACCOUNT_TRANSFER) {
            return canonicalSha256(
                id, partyId, operationType, debtorAccountId, creditorIban, creditorName, amount, currency, reference,
            )
        }
        val canonicalAmount = moneyOf(amount).setScale(2, RoundingMode.UNNECESSARY).toPlainString()
        val form = buildString {
            append("openbank.payment-proposal.v2\n")
            append("proposalId=").append(id).append('\n')
            append("partyId=").append(partyId).append('\n')
            append("operationType=").append(OWN_ACCOUNT_TRANSFER).append('\n')
            append("debtorAccountId=").append(debtorAccountId).append('\n')
            append("destinationAccountId=").append(requireNotNull(destinationAccountId)).append('\n')
            append("amount=").append(canonicalAmount).append('\n')
            append("currency=").append(currency).append('\n')
        }
        return sha256(form)
    }

    fun domesticBody(mapper: ObjectMapper): String =
        draft(BankPaymentDraft.Destination.Domestic(creditorIban, creditorName)).initiationBody(mapper)

    fun sepaBody(mapper: ObjectMapper): String =
        draft(BankPaymentDraft.Destination.Sepa(creditorIban, creditorName)).initiationBody(mapper)

    private fun draft(destination: BankPaymentDraft.Destination) = BankPaymentDraft(
        debtorAccountId.toString(),
        destination,
        amount,
        currency,
        reference,
    )

    companion object {
        const val APPROVAL_PREFIX = "mcp-proposal:"
        const val OWN_ACCOUNT_TRANSFER = "OWN_ACCOUNT_TRANSFER"

        /** Same rule as the store (ADR-0383 D7): NFC, no Cc/Cf/Zl/Zp/Cs/Co/Cn, no markup, no `://`. */
        private val UNSAFE = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cs}\\p{Co}\\p{Cn}<>\\[\\]`]|://")

        fun safeText(value: String): Boolean =
            Normalizer.isNormalized(value, Normalizer.Form.NFC) && !UNSAFE.containsMatchIn(value)
        private const val DOMAIN = "openbank.payment-proposal.v1"

        @Suppress("LongParameterList")
        fun canonicalSha256(
            id: UUID,
            partyId: UUID,
            operationType: String,
            debtorAccountId: UUID,
            creditorIban: String,
            creditorName: String,
            amount: String,
            currency: String,
            reference: String?,
        ): String {
            val canonicalAmount = moneyOf(amount).setScale(2, RoundingMode.UNNECESSARY).toPlainString()
            val form = buildString {
                append(DOMAIN).append('\n')
                append("proposalId=").append(id).append('\n')
                append("partyId=").append(partyId).append('\n')
                append("operationType=").append(operationType).append('\n')
                append("debtorAccountId=").append(debtorAccountId).append('\n')
                append("creditorIban=").append(creditorIban).append('\n')
                append("creditorName=").append(creditorName).append('\n')
                append("amount=").append(canonicalAmount).append('\n')
                append("currency=").append(currency).append('\n')
                append("reference=").append(reference.orEmpty()).append('\n')
            }
            return sha256(form)
        }

        private fun sha256(form: String): String = MessageDigest.getInstance("SHA-256")
            .digest(form.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

        /** Null for anything that is not a well-formed proposal (treated as not found). */
        fun parse(mapper: ObjectMapper, json: String): CustomerMcpProposal? = runCatching {
            val n = mapper.readTree(json)
            fun t(f: String): String = n.path(f).takeIf { it.isTextual }?.asText() ?: error("missing $f")
            val operationType = t("operationType")
            val ownTransfer = operationType == OWN_ACCOUNT_TRANSFER
            fun creditor(f: String): String = if (ownTransfer && n.path(f).isNull) "" else t(f)
            CustomerMcpProposal(
                id = UUID.fromString(t("id")),
                partyId = UUID.fromString(t("partyId")),
                status = t("status"),
                mcpClientId = t("mcpClientId"),
                operationType = operationType,
                debtorAccountId = UUID.fromString(t("debtorAccountId")),
                creditorIban = creditor("creditorIban"),
                creditorName = creditor("creditorName"),
                amount = t("amount"),
                currency = t("currency"),
                reference = n.path("reference").takeIf { it.isTextual }?.asText(),
                payloadSha256 = t("payloadSha256"),
                approvalRequestId = t("approvalRequestId"),
                expiresAt = OffsetDateTime.parse(t("expiresAt")),
                executedPaymentId = n.path("executedPaymentId").takeIf { it.isTextual }?.asText(),
                destinationAccountId = n.path("destinationAccountId").takeIf { !it.isMissingNode && !it.isNull }
                    ?.let { UUID.fromString(t("destinationAccountId")) },
            )
        }.getOrNull()
    }
}

private fun moneyOf(amount: String): BigDecimal =
    requireNotNull(DecimalBounds.MONEY.parse(amount)) { "amount is not a decimal within bounds" }
