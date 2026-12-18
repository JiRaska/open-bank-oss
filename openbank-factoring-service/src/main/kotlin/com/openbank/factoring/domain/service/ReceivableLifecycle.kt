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
        require(receivable.status == ReceivableStatus.FUNDED || receivable.status == ReceivableStatus.RECOURSED) {
            "Cash can only be applied to funded or recoursed receivables"
        }
        require(amount > Money.ZERO && amount <= receivable.outstandingValue) { "Payment exceeds outstanding value" }
        val outstanding = receivable.outstandingValue - amount
        return receivable.copy(
            status = if (outstanding == Money.ZERO) ReceivableStatus.SETTLED else receivable.status,
            outstandingValue = outstanding,
            collectedAmount = receivable.collectedAmount + amount,
        )
    }

    fun creditNote(receivable: Receivable, amount: Money): Receivable {
        require(receivable.status == ReceivableStatus.FUNDED || receivable.status == ReceivableStatus.RECOURSED) {
            "Credit note requires a funded or recoursed receivable"
        }
        val outstanding = FactoringCalculator.remainingAfterCredit(
            receivable.originalValue,
            receivable.collectedAmount,
            receivable.creditedAmount + amount,
        )
        val outstandingPrincipal = receivable.fundedAmount - minOf(receivable.collectedAmount, receivable.fundedAmount)
        require(outstandingPrincipal <= outstanding) {
            "Credit note cannot reduce value below outstanding financed principal"
        }
        return receivable.copy(outstandingValue = outstanding, creditedAmount = receivable.creditedAmount + amount)
    }

    fun recourse(receivable: Receivable): Receivable {
        require(receivable.status == ReceivableStatus.FUNDED) { "Only a funded receivable can be recoursed" }
        require(receivable.outstandingValue > Money.ZERO) { "A settled receivable cannot be recoursed" }
        return receivable.copy(status = ReceivableStatus.RECOURSED, recourseAmount = receivable.outstandingValue)
    }
}
