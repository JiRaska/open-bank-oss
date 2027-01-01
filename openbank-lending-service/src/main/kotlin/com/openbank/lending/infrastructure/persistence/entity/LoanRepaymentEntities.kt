// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.entity

import com.openbank.lending.domain.model.LoanExitKind
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.libs.product.ir.RepaymentComponent
import io.quarkus.hibernate.reactive.panache.PanacheEntityBase
import jakarta.persistence.Column
import jakarta.persistence.Embeddable
import jakarta.persistence.EmbeddedId
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.io.Serializable
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/** V43: a repayment's committed intent and later its receipt; the database refuses to rewrite it. */
@Entity
@Table(name = "loan_repayment")
class LoanRepaymentEntity : PanacheEntityBase() {
    @Id
    @Column(columnDefinition = "uuid")
    var id: UUID = UUID(0, 0)

    @Column(name = "loan_id", columnDefinition = "uuid")
    var loanId: UUID = UUID(0, 0)

    @Column(name = "source", length = 16)
    @Enumerated(EnumType.STRING)
    var source: RepaymentSource = RepaymentSource.AMOUNT

    @Column(name = "idempotency_key")
    var idempotencyKey: String = ""

    @Column(name = "target_installment_id", columnDefinition = "uuid")
    var targetInstallmentId: UUID? = null

    @Column(name = "amount", precision = 20, scale = 2)
    var amount: BigDecimal = BigDecimal.ZERO

    @Column(name = "currency", length = 3, columnDefinition = "char(3)")
    var currency: String = "EUR"

    @Column(name = "allocation_order", length = 64)
    var allocationOrder: String = ""

    @Column(name = "debit_reference", length = 160)
    var debitReference: String = ""

    @Column(name = "business_date")
    var businessDate: LocalDate = LocalDate.EPOCH

    @Column(name = "requested_by")
    var requestedBy: String = ""

    @Column(name = "requested_at")
    var requestedAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "status", length = 16)
    @Enumerated(EnumType.STRING)
    var status: RepaymentStatus = RepaymentStatus.PENDING

    @Column(name = "debit_attempts")
    var debitAttempts: Int = 0

    @Column(name = "debit_account_id", columnDefinition = "uuid")
    var debitAccountId: UUID? = null

    @Column(name = "debit_confirmed_at")
    var debitConfirmedAt: OffsetDateTime? = null

    @Column(name = "synthetic")
    var synthetic: Boolean = false

    /** When the recovery job may next pick the repayment up while it is PENDING. */
    @Column(name = "next_recovery_at")
    var nextRecoveryAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "finished_at")
    var finishedAt: OffsetDateTime? = null

    @Column(name = "refusal_code", length = 64)
    var refusalCode: String? = null

    @Column(name = "refusal_reason", length = 512)
    var refusalReason: String? = null
}

@Embeddable
data class LoanRepaymentLineId(
    @Column(name = "repayment_id", columnDefinition = "uuid")
    var repaymentId: UUID = UUID(0, 0),
    @Column(name = "line_number")
    var lineNumber: Int = 0,
) : Serializable {
    private companion object {
        const val serialVersionUID = 1L
    }
}

@Entity
@Table(name = "loan_repayment_allocation")
class LoanRepaymentAllocationEntity : PanacheEntityBase() {
    @EmbeddedId
    var id: LoanRepaymentLineId = LoanRepaymentLineId()

    @Column(name = "installment_id", columnDefinition = "uuid")
    var installmentId: UUID = UUID(0, 0)

    @Column(name = "installment_number")
    var installmentNumber: Int = 0

    @Column(name = "component", length = 16)
    @Enumerated(EnumType.STRING)
    var component: RepaymentComponent = RepaymentComponent.PRINCIPAL

    @Column(name = "amount", precision = 20, scale = 2)
    var amount: BigDecimal = BigDecimal.ZERO

    @Column(name = "posting_reference", length = 160)
    var postingReference: String = ""
}

/** V43: the loan's backfilled ledger legs are being offset, or were. Written once, never removed. */
@Entity
@Table(name = "loan_ledger_void")
class LoanLedgerVoidEntity : PanacheEntityBase() {
    @Id
    @Column(name = "loan_id", columnDefinition = "uuid")
    lateinit var loanId: UUID

    @Column(name = "void_request_id", columnDefinition = "uuid")
    lateinit var voidRequestId: UUID

    @Column(name = "started_at")
    lateinit var startedAt: OffsetDateTime
}

/** V45: the committed intent of a settlement or withdrawal; the database refuses to rewrite it. */
@Entity
@Table(name = "loan_exit")
class LoanExitEntity : PanacheEntityBase() {
    @Id
    @Column(name = "loan_id", columnDefinition = "uuid")
    var loanId: UUID = UUID(0, 0)

    @Column(name = "kind", length = 16)
    @Enumerated(EnumType.STRING)
    var kind: LoanExitKind = LoanExitKind.SETTLEMENT

    @Column(name = "settlement_quote_id", columnDefinition = "uuid")
    var settlementQuoteId: UUID? = null

    @Column(name = "currency", length = 3, columnDefinition = "char(3)")
    var currency: String = "EUR"

    @Column(name = "principal_amount", precision = 20, scale = 2)
    var principalAmount: BigDecimal = BigDecimal.ZERO

    @Column(name = "principal_reference", length = 160)
    var principalReference: String = ""

    @Column(name = "charge_amount", precision = 20, scale = 2)
    var chargeAmount: BigDecimal = BigDecimal.ZERO

    @Column(name = "charge_reference", length = 160)
    var chargeReference: String = ""

    @Column(name = "business_date")
    var businessDate: LocalDate = LocalDate.EPOCH

    @Column(name = "requested_by")
    var requestedBy: String = ""

    @Column(name = "requested_at")
    var requestedAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "synthetic")
    var synthetic: Boolean = false

    @Column(name = "next_recovery_at")
    var nextRecoveryAt: OffsetDateTime = OffsetDateTime.MIN

    @Column(name = "completed_at")
    var completedAt: OffsetDateTime? = null

    @Column(name = "cash_debit_account_id", columnDefinition = "uuid")
    var cashDebitAccountId: UUID? = null

    @Column(name = "cash_debit_nonce", columnDefinition = "uuid")
    var cashDebitNonce: UUID? = null
}
