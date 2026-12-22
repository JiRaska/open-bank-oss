// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.domain.service

import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus

object ReceivableLifecycle {
    fun verify(receivable: Receivable, verifier: String): Receivable {
        require(receivable.status == ReceivableStatus.SUBMITTED) { "Only a submitted receivable can be verified" }
        require(verifier.isNotBlank()) { "Verifier identity is required" }
        return receivable.copy(status = ReceivableStatus.VERIFIED, verifiedBy = verifier)
    }

    fun approve(receivable: Receivable, approver: String): Receivable {
        require(receivable.status == ReceivableStatus.VERIFIED) { "Only a verified receivable can be approved" }
        require(approver.isNotBlank() && approver != receivable.verifiedBy) { "Approver must differ from verifier" }
        return receivable.copy(status = ReceivableStatus.APPROVED, approvedBy = approver)
    }

    fun fund(
        receivable: Receivable,
        terms: FundingTerms,
        facilityLimit: Money,
        facilityExposure: Money,
        debtorLimit: Money,
        debtorExposure: Money,
    ): Receivable {
        require(receivable.status == ReceivableStatus.APPROVED) { "Only an approved receivable can be funded" }
        val available = BorrowingBaseCalculator.availability(
            facilityLimit,
            facilityExposure,
            debtorLimit,
            debtorExposure,
            receivable.originalValue,
            terms,
        )
        require(available.availableAdvance == available.eligibleAdvance) {
            "Insufficient facility or cross-client debtor headroom"
        }
        require(available.eligibleAdvance > Money.ZERO) { "The advance rounds to zero" }
        return receivable.copy(status = ReceivableStatus.FUNDING_PENDING, fundedAmount = available.eligibleAdvance)
    }

    fun completeFunding(receivable: Receivable, journalId: String, recordOnlyId: String): Receivable {
        require(receivable.status == ReceivableStatus.FUNDING_PENDING) { "Only pending funding can complete" }
        require(journalId.isNotBlank() && recordOnlyId.isNotBlank()) {
            "Ledger and record-only references are required"
        }
        return receivable.copy(
            status = ReceivableStatus.FUNDED,
            fundingJournalId = journalId,
            fundingRecordOnlyId = recordOnlyId,
        )
    }

    fun applyPayment(receivable: Receivable, amount: Money): Receivable {
        require(receivable.status == ReceivableStatus.FUNDED) { "Cash can only be applied to a funded receivable" }
        require(amount > Money.ZERO && amount <= receivable.outstandingValue) { "Payment exceeds outstanding value" }
        return receivable.copy(
            outstandingValue = receivable.outstandingValue - amount,
            collectedAmount = receivable.collectedAmount + amount,
        ).settledWhenPaid()
    }

    /** A credit note is paid from the seller's reserve; anything above it needs recourse. */
    fun creditNote(receivable: Receivable, amount: Money, reserveBalance: Money): Receivable {
        require(receivable.status == ReceivableStatus.FUNDED) { "Credit note requires a funded receivable" }
        require(amount <= reserveBalance) { "Credit note exceeds the remaining reserve" }
        val outstanding = FactoringCalculator.remainingAfterCredit(
            receivable.originalValue,
            receivable.collectedAmount + receivable.creditedAmount,
            amount,
        )
        return receivable.copy(
            outstandingValue = outstanding,
            creditedAmount = receivable.creditedAmount + amount,
        ).settledWhenPaid()
    }

    fun requestRecourse(receivable: Receivable): Receivable {
        require(receivable.status == ReceivableStatus.FUNDED) { "Only a funded receivable can be recoursed" }
        require(receivable.outstandingValue > Money.ZERO) { "A settled receivable cannot be recoursed" }
        return receivable.copy(status = ReceivableStatus.RECOURSE_PENDING)
    }

    /** The unpaid part goes back to the seller, so it is no longer the bank's asset. */
    fun completeRecourse(receivable: Receivable): Receivable {
        require(receivable.status == ReceivableStatus.RECOURSE_PENDING) { "Only a pending recourse can complete" }
        return receivable.copy(
            status = ReceivableStatus.RECOURSED,
            recourseAmount = receivable.outstandingValue,
            outstandingValue = Money.ZERO,
        )
    }

    private fun Receivable.settledWhenPaid() =
        if (outstandingValue == Money.ZERO) copy(status = ReceivableStatus.SETTLED) else this
}
