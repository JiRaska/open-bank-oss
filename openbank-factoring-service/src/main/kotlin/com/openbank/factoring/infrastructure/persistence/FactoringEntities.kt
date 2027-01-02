// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

@Entity
@Table(name = "factoring_facilities")
class FacilityEntity(
    @Id var id: String = "",
    @Column(name = "seller_id", nullable = false) var sellerId: String = "",
    @Column(name = "credit_limit", nullable = false) var creditLimit: BigDecimal = BigDecimal.ZERO,
    @Column(name = "advance_rate", nullable = false) var advanceRate: BigDecimal = BigDecimal.ZERO,
    @Column(name = "fee_rate", nullable = false) var feeRate: BigDecimal = BigDecimal.ZERO,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "factoring_debtor_limits")
class DebtorLimitEntity(
    @Id @Column(name = "debtor_ico") var debtorIco: String = "",
    @Column(name = "credit_limit", nullable = false) var creditLimit: BigDecimal = BigDecimal.ZERO,
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now(),
    @Column(nullable = false) var version: Long = 1,
)

@Entity
@Table(name = "factoring_receivables")
class ReceivableEntity(
    @Id var id: String = "",
    @Column(name = "facility_id", nullable = false) var facilityId: String = "",
    @Column(name = "seller_id", nullable = false) var sellerId: String = "",
    @Column(name = "debtor_ico", nullable = false) var debtorIco: String = "",
    @Column(name = "invoice_number", nullable = false) var invoiceNumber: String = "",
    @Column(name = "invoice_key", nullable = false) var invoiceKey: String = "",
    @Column(name = "original_value", nullable = false) var originalValue: BigDecimal = BigDecimal.ZERO,
    @Column(name = "outstanding_value", nullable = false) var outstandingValue: BigDecimal = BigDecimal.ZERO,
    @Column(name = "funded_amount", nullable = false) var fundedAmount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "collected_amount", nullable = false) var collectedAmount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "credited_amount", nullable = false) var creditedAmount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "recourse_amount", nullable = false) var recourseAmount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "due_date", nullable = false) var dueDate: LocalDate = LocalDate.now(),
    @Column(nullable = false) var status: String = "SUBMITTED",
    @Column(name = "verified_by") var verifiedBy: String? = null,
    @Column(name = "approved_by") var approvedBy: String? = null,
    @Column(name = "funding_journal_id") var fundingJournalId: String? = null,
    @Column(name = "funding_record_only_id") var fundingRecordOnlyId: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now(),
    @Version @Column(nullable = false) var version: Long = 0,
    @Column(name = "reserve_on_payable", nullable = false) var reserveOnPayable: Boolean = false,
)

@Entity
@Table(name = "factoring_receipts")
class ReceiptEntity(
    @Id var id: String = "",
    @Column(name = "external_id", nullable = false) var externalId: String = "",
    @Column(nullable = false) var amount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "allocated_amount", nullable = false) var allocatedAmount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "received_at", nullable = false) var receivedAt: Instant = Instant.now(),
    @Version @Column(nullable = false) var version: Long = 0,
)

@Entity
@Table(name = "factoring_allocations")
class AllocationEntity(
    @Id var id: String = "",
    @Column(name = "receipt_id", nullable = false) var receiptId: String = "",
    @Column(name = "receivable_id", nullable = false) var receivableId: String = "",
    @Column(nullable = false) var amount: BigDecimal = BigDecimal.ZERO,
    @Column(name = "journal_id") var journalId: String? = null,
    @Column(name = "record_only_id") var recordOnlyId: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now(),
)

@Entity
@Table(name = "factoring_accounting_operations")
class AccountingOperationEntity(
    @Id var id: String = "",
    @Column(nullable = false) var kind: String = "",
    @Column(name = "aggregate_id", nullable = false) var aggregateId: String = "",
    @Column(name = "receivable_id", nullable = false) var receivableId: String = "",
    @Column(nullable = false) var amount: BigDecimal = BigDecimal.ZERO,
    @Column(nullable = false) var actor: String = "",
    @Column(name = "entry_date", nullable = false) var entryDate: LocalDate = LocalDate.now(),
    @Column(name = "transaction_id", nullable = false) var transactionId: String = "",
    @Column(name = "idempotency_key", nullable = false, unique = true) var idempotencyKey: String = "",
    @Column(nullable = false) var status: String = "PENDING",
    @Column(name = "journal_id") var journalId: String? = null,
    @Column(name = "record_only_id") var recordOnlyId: String? = null,
    @Column var failure: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now(),
    @Column(name = "updated_at", nullable = false) var updatedAt: Instant = Instant.now(),
)

@Entity
@Table(name = "factoring_events")
class FactoringEventEntity(
    @Id var id: String = "",
    @Column(name = "aggregate_id", nullable = false) var aggregateId: String = "",
    @Column(name = "event_type", nullable = false) var eventType: String = "",
    @Column(nullable = false) var actor: String = "",
    @Column(nullable = false) var details: String = "",
    @Column(name = "occurred_at", nullable = false) var occurredAt: Instant = Instant.now(),
)

@Entity
@Table(name = "factoring_idempotency_commands")
class IdempotencyEntity(
    @Id @Column(name = "command_key") var commandKey: String = "",
    @Column(name = "request_hash", nullable = false) var requestHash: String = "",
    @Column(name = "result_ref") var resultRef: String? = null,
    @Column(name = "created_at", nullable = false) var createdAt: Instant = Instant.now(),
)
