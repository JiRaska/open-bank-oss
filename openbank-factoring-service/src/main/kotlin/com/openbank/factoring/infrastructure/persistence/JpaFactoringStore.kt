// SPDX-License-Identifier: Apache-2.0
package com.openbank.factoring.infrastructure.persistence

import com.openbank.factoring.application.FactoringConflictException
import com.openbank.factoring.application.port.out.CommandReservation
import com.openbank.factoring.application.port.out.FactoringStore
import com.openbank.factoring.domain.model.AccountingKind
import com.openbank.factoring.domain.model.AccountingOperation
import com.openbank.factoring.domain.model.AccountingStatus
import com.openbank.factoring.domain.model.Allocation
import com.openbank.factoring.domain.model.DebtorLimit
import com.openbank.factoring.domain.model.DebtorLimitReview
import com.openbank.factoring.domain.model.DebtorLimitReviewStatus
import com.openbank.factoring.domain.model.Facility
import com.openbank.factoring.domain.model.FactoringEvent
import com.openbank.factoring.domain.model.FundingTerms
import com.openbank.factoring.domain.model.Money
import com.openbank.factoring.domain.model.Receipt
import com.openbank.factoring.domain.model.Receivable
import com.openbank.factoring.domain.model.ReceivableStatus
import com.openbank.factoring.domain.model.invoiceKey
import jakarta.enterprise.context.ApplicationScoped
import jakarta.inject.Inject
import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import java.math.BigDecimal
import java.time.Instant

@Suppress("TooManyFunctions") // Implements the single cohesive FactoringStore contract.
@ApplicationScoped
class JpaFactoringStore @Inject constructor(private val em: EntityManager) : FactoringStore {
    override fun facility(id: String) = em.find(FacilityEntity::class.java, id)?.toDomain()
    override fun facilityBySeller(sellerId: String) = em.createQuery(
        "SELECT f FROM FacilityEntity f WHERE f.sellerId = :seller",
        FacilityEntity::class.java,
    ).setParameter("seller", sellerId).resultList.firstOrNull()?.toDomain()
    override fun saveFacility(facility: Facility) = em.persist(facility.toEntity())
    override fun debtorLimit(ico: String) = em.find(DebtorLimitEntity::class.java, ico)?.toDomain()
    override fun lockDebtorLimit(ico: String): DebtorLimit? {
        capacityLock("debtor:$ico")
        return em.find(DebtorLimitEntity::class.java, ico)?.also { em.refresh(it) }?.toDomain()
    }

    override fun saveLimitReview(review: DebtorLimitReview) {
        if (review.status == DebtorLimitReviewStatus.PENDING) {
            em.persist(review.toEntity())
            return
        }
        em.merge(review.toEntity())
        if (review.status == DebtorLimitReviewStatus.APPROVED) {
            em.merge(
                DebtorLimitEntity(
                    review.debtorIco,
                    review.proposedLimit.amount,
                    requireNotNull(review.decidedAt),
                    review.baselineVersion + 1,
                ),
            )
        }
    }

    override fun limitReview(id: String) = em.find(DebtorLimitReviewEntity::class.java, id)?.toReview()
    override fun lockLimitReview(id: String) = em.find(DebtorLimitReviewEntity::class.java, id)
        ?.also { em.refresh(it, LockModeType.PESSIMISTIC_WRITE) }?.toReview()
    override fun pendingLimitReviews(now: Instant, limit: Int) = em.createQuery(
        "SELECT r FROM DebtorLimitReviewEntity r WHERE r.status = 'PENDING' AND r.expiresAt > :now " +
            "ORDER BY r.proposedAt, r.id",
        DebtorLimitReviewEntity::class.java,
    ).setParameter("now", now).setMaxResults(limit).resultList.map { it.toReview() }

    override fun receivable(id: String) = em.find(ReceivableEntity::class.java, id)?.toDomain()
    override fun receivableByInvoice(sellerId: String, debtorIco: String, invoiceNumber: String) = em.createQuery(
        "SELECT r FROM ReceivableEntity r WHERE r.sellerId = :seller AND r.debtorIco = :ico AND r.invoiceKey = :invoice",
        ReceivableEntity::class.java,
    ).setParameter(
        "seller",
        sellerId,
    ).setParameter("ico", debtorIco).setParameter("invoice", invoiceKey(invoiceNumber))
        .resultList.firstOrNull()?.toDomain()
    override fun saveReceivable(receivable: Receivable) {
        val createdAt = em.find(ReceivableEntity::class.java, receivable.id)?.createdAt
        em.merge(receivable.toEntity(createdAt))
    }
    override fun activeReceivables() = active(null)
    override fun activeOfDebtor(ico: String) = active(ico)

    private fun active(ico: String?): List<Receivable> {
        val scope = if (ico == null) "" else " AND r.debtorIco = :ico"
        val query = em.createQuery(
            "SELECT r FROM ReceivableEntity r WHERE r.status IN ('FUNDING_PENDING', 'FUNDED', 'RECOURSE_PENDING')" +
                scope,
            ReceivableEntity::class.java,
        )
        if (ico != null) query.setParameter("ico", ico)
        return query.resultList.map { it.toDomain() }
    }

    override fun allReceivables() =
        em.createQuery("SELECT r FROM ReceivableEntity r", ReceivableEntity::class.java).resultList.map {
            it.toDomain()
        }
    override fun receipt(id: String) = em.find(ReceiptEntity::class.java, id)?.toDomain()
    override fun receiptByExternalId(externalId: String) = em.createQuery(
        "SELECT r FROM ReceiptEntity r WHERE r.externalId = :external",
        ReceiptEntity::class.java,
    ).setParameter("external", externalId).resultList.firstOrNull()?.toDomain()
    override fun saveReceipt(receipt: Receipt) {
        val receivedAt = em.find(ReceiptEntity::class.java, receipt.id)?.receivedAt
        em.merge(receipt.toEntity(receivedAt))
    }
    override fun lockReceipt(id: String) {
        em.find(ReceiptEntity::class.java, id, LockModeType.PESSIMISTIC_WRITE)
    }
    override fun allocationsForReceipt(receiptId: String) = em.createQuery(
        "SELECT a FROM AllocationEntity a WHERE a.receiptId = :receipt",
        AllocationEntity::class.java,
    ).setParameter("receipt", receiptId).resultList.map { it.toDomain() }
    override fun saveAllocation(allocation: Allocation) {
        val createdAt = em.find(AllocationEntity::class.java, allocation.id)?.createdAt
        em.merge(allocation.toEntity(createdAt))
    }
    override fun allocation(id: String) = em.find(AllocationEntity::class.java, id)?.toDomain()
    override fun saveAccounting(operation: AccountingOperation) {
        val createdAt = em.find(AccountingOperationEntity::class.java, operation.id)?.createdAt
        em.merge(operation.toEntity(createdAt))
    }
    override fun accounting(id: String) = em.find(AccountingOperationEntity::class.java, id)?.toDomain()
    override fun lockAccounting(id: String) = em.find(AccountingOperationEntity::class.java, id)
        ?.also { em.refresh(it, LockModeType.PESSIMISTIC_WRITE) }?.toDomain()
    override fun accountingFor(kind: String, aggregateId: String) = em.createQuery(
        "SELECT a FROM AccountingOperationEntity a WHERE a.kind = :kind AND a.aggregateId = :aggregate",
        AccountingOperationEntity::class.java,
    ).setParameter("kind", kind).setParameter("aggregate", aggregateId).resultList.firstOrNull()?.toDomain()
    override fun pendingAccounting() = em.createQuery(
        "SELECT a FROM AccountingOperationEntity a WHERE a.status IN ('PENDING', 'POSTED') ORDER BY a.createdAt",
        AccountingOperationEntity::class.java,
    ).resultList.map { it.toDomain() }
    override fun hasUnfinishedAccounting(receivableId: String) = em.createQuery(
        "SELECT COUNT(a) FROM AccountingOperationEntity a WHERE a.receivableId = :receivable AND a.status <> 'RECORDED'",
        Long::class.javaObjectType,
    ).setParameter("receivable", receivableId).singleResult > 0
    override fun tryLockAccountingDispatch(): Boolean = em.createNativeQuery(
        "SELECT pg_try_advisory_xact_lock(hashtext('factoring-accounting-dispatch'))",
    ).singleResult as Boolean

    override fun appendEvent(event: FactoringEvent) = em.persist(
        FactoringEventEntity(event.id, event.aggregateId, event.type, event.actor, event.details, event.occurredAt),
    )
    override fun events(aggregateId: String) = em.createQuery(
        "SELECT e FROM FactoringEventEntity e WHERE e.aggregateId = :aggregate ORDER BY e.occurredAt, e.id",
        FactoringEventEntity::class.java,
    ).setParameter("aggregate", aggregateId).resultList.map {
        FactoringEvent(it.id, it.aggregateId, it.eventType, it.actor, it.details, it.occurredAt)
    }
    override fun beginCommand(key: String, fingerprint: String): CommandReservation {
        val inserted = em.createNativeQuery(
            "INSERT INTO factoring_idempotency_commands (command_key, request_hash, created_at) VALUES (?1, ?2, CURRENT_TIMESTAMP) ON CONFLICT DO NOTHING",
        ).setParameter(1, key).setParameter(2, fingerprint).executeUpdate() == 1
        if (inserted) return CommandReservation(acquired = true)
        val current = em.find(IdempotencyEntity::class.java, key)
            ?: throw FactoringConflictException("Command reservation could not be read")
        if (current.requestHash !=
            fingerprint
        ) {
            throw FactoringConflictException("Idempotency key was used for another request")
        }
        if (current.resultRef == null) throw FactoringConflictException("An identical command is already in progress")
        return CommandReservation(acquired = false, resultRef = current.resultRef)
    }

    override fun completeCommand(key: String, fingerprint: String, result: String) {
        val current = em.find(IdempotencyEntity::class.java, key)
        check(current != null && current.requestHash == fingerprint) {
            "Command reservation does not belong to this request"
        }
        current.resultRef = result
    }

    override fun abandonCommand(key: String, fingerprint: String) {
        val current = em.find(IdempotencyEntity::class.java, key)
        if (current != null && current.requestHash == fingerprint && current.resultRef == null) em.remove(current)
    }

    override fun lockReceivable(id: String) {
        em.find(ReceivableEntity::class.java, id, LockModeType.PESSIMISTIC_WRITE)
    }

    override fun lockBorrowingBase(facilityId: String, debtorIco: String) {
        // One deterministic lock order serializes concurrent funding against the same capacity.
        listOf("facility:$facilityId", "debtor:$debtorIco").sorted().forEach(::capacityLock)
    }

    private fun capacityLock(resource: String) {
        em.createNativeQuery("SELECT pg_advisory_xact_lock(hashtext(?1))").setParameter(1, resource).singleResult
    }

    private fun money(value: BigDecimal) = Money(value.toPlainString(), "CZK")
    private fun FacilityEntity.toDomain() =
        Facility(id, sellerId, money(creditLimit), FundingTerms(advanceRate, feeRate))
    private fun Facility.toEntity() = FacilityEntity(id, sellerId, creditLimit.amount, terms.advanceRate, terms.feeRate)
    private fun DebtorLimitEntity.toDomain() = DebtorLimit(debtorIco, money(creditLimit), version)
    private fun ReceiptEntity.toDomain() = Receipt(id, externalId, money(amount), money(allocatedAmount), version)
    private fun Receipt.toEntity(receivedAt: java.time.Instant?) = ReceiptEntity(
        id,
        externalId,
        amount.amount,
        allocatedAmount.amount,
        receivedAt ?: java.time.Instant.now(),
        version,
    )
    private fun AllocationEntity.toDomain() =
        Allocation(id, receiptId, receivableId, money(amount), journalId, recordOnlyId)
    private fun Allocation.toEntity(createdAt: java.time.Instant?) = AllocationEntity(
        id = id,
        receiptId = receiptId,
        receivableId = receivableId,
        amount = amount.amount,
        journalId = journalId,
        recordOnlyId = recordOnlyId,
        createdAt = createdAt ?: java.time.Instant.now(),
    )
    private fun AccountingOperationEntity.toDomain() = AccountingOperation(
        id, AccountingKind.valueOf(kind), aggregateId, receivableId, money(amount), actor, entryDate,
        transactionId, idempotencyKey, AccountingStatus.valueOf(status), journalId, recordOnlyId, failure,
    )
    private fun AccountingOperation.toEntity(createdAt: java.time.Instant?) = AccountingOperationEntity(
        id = id, kind = kind.name, aggregateId = aggregateId, receivableId = receivableId,
        amount = amount.amount, actor = actor, entryDate = entryDate, transactionId = transactionId,
        idempotencyKey = idempotencyKey, status = status.name, journalId = journalId,
        recordOnlyId = recordOnlyId, failure = failure, createdAt = createdAt ?: java.time.Instant.now(),
    )
    private fun ReceivableEntity.toDomain() = Receivable(
        id = id, facilityId = facilityId, sellerId = sellerId, debtorIco = debtorIco,
        invoiceNumber = invoiceNumber, originalValue = money(originalValue), dueDate = dueDate,
        status = ReceivableStatus.valueOf(status), verifiedBy = verifiedBy, approvedBy = approvedBy,
        fundedAmount = money(fundedAmount), outstandingValue = money(outstandingValue),
        collectedAmount = money(collectedAmount), creditedAmount = money(creditedAmount),
        recourseAmount = money(recourseAmount), fundingJournalId = fundingJournalId,
        fundingRecordOnlyId = fundingRecordOnlyId, version = version,
        reserveOnPayable = reserveOnPayable,
    )
    private fun Receivable.toEntity(createdAt: java.time.Instant?) = ReceivableEntity(
        id = id, facilityId = facilityId, sellerId = sellerId, debtorIco = debtorIco,
        invoiceNumber = invoiceNumber, invoiceKey = invoiceKey(invoiceNumber), originalValue = originalValue.amount,
        outstandingValue = outstandingValue.amount,
        fundedAmount = fundedAmount.amount, collectedAmount = collectedAmount.amount,
        creditedAmount = creditedAmount.amount, recourseAmount = recourseAmount.amount,
        dueDate = dueDate, status = status.name, verifiedBy = verifiedBy, approvedBy = approvedBy,
        fundingJournalId = fundingJournalId, fundingRecordOnlyId = fundingRecordOnlyId,
        createdAt = createdAt ?: java.time.Instant.now(), version = version,
        reserveOnPayable = reserveOnPayable,
    )
}
