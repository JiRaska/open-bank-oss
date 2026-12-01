// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.delegation.domain.model

import java.math.BigDecimal
import java.util.UUID

/**
 * Version-two instruction for a transfer between two accounts the assistant picked and the bank verified.
 * This payload has no external payee representation.
 */
internal data class OwnAccountTransferProposalPayload(
    override val debtorAccountId: UUID,
    val destinationAccountId: UUID,
    override val amount: BigDecimal,
    override val currency: String,
) : PaymentProposalInstruction {
    override val operationType = PaymentProposalOperationType.OWN_ACCOUNT_TRANSFER

    init {
        require(debtorAccountId != destinationAccountId) { "source and destination accounts must differ" }
        require(currency == "CZK" || currency == "EUR") { "transfer proposal currency must be CZK or EUR" }
        require(amount.signum() > 0 && amount <= PaymentProposalPayload.MAX_AMOUNT) {
            "transfer proposal amount is outside the allowed range"
        }
        require(amount.scale() <= 2) { "transfer proposal amount must have at most two fractional digits" }
    }

    fun canonicalForm(proposalId: UUID, partyId: UUID): String = buildString {
        append("openbank.payment-proposal.v2\n")
        append("proposalId=").append(proposalId).append('\n')
        append("partyId=").append(partyId).append('\n')
        append("operationType=OWN_ACCOUNT_TRANSFER\n")
        append("debtorAccountId=").append(debtorAccountId).append('\n')
        append("destinationAccountId=").append(destinationAccountId).append('\n')
        append("amount=").append(canonicalAmount).append('\n')
        append("currency=").append(currency).append('\n')
    }

    override fun sameInstructionAs(other: PaymentProposalInstruction): Boolean =
        other is OwnAccountTransferProposalPayload &&
            debtorAccountId == other.debtorAccountId &&
            destinationAccountId == other.destinationAccountId &&
            amount.compareTo(other.amount) == 0 &&
            currency == other.currency

    fun canonicalSha256(proposalId: UUID, partyId: UUID): String = proposalSha256(canonicalForm(proposalId, partyId))
}
