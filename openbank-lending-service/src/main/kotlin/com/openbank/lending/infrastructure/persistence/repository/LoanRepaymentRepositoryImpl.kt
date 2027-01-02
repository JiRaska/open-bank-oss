// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.CashDebit
import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.application.port.out.PendingRepayments
import com.openbank.lending.domain.model.AllocatedComponent
import com.openbank.lending.domain.model.LoanExit
import com.openbank.lending.domain.model.LoanExitPart
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentLine
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.lending.infrastructure.persistence.entity.LoanExitEntity
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentAllocationEntity
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentEntity
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentLineId
import com.openbank.lending.infrastructure.persistence.mapper.toAllocationOrder
import com.openbank.lending.infrastructure.persistence.mapper.toColumn
import com.openbank.libs.domain.identifiers.Ids
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
import com.openbank.libs.product.ir.RepaymentComponent
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@ApplicationScoped
// One adapter method per port method (hexagonal), like the fleet's other *RepositoryImpl.
@Suppress("TooManyFunctions")
class LoanRepaymentRepositoryImpl(private val sf: Mutiny.SessionFactory) : LoanRepaymentRepository {

    override fun create(repayment: LoanRepayment): Uni<LoanRepayment> = sf.withTransaction { s ->
        repayment.lineEntities()
            .fold(s.persist(repayment.toEntity())) { saved, line -> saved.flatMap { s.persist(line) } }
            // Flushed here so a broken uniqueness rule fails this call and not some later statement.
            .flatMap { s.flush() }
            .replaceWith(repayment)
    }

    override fun findById(id: UUID): Uni<LoanRepayment?> = findOne("r.id = :id") { it.setParameter("id", id) }

    override fun findByKey(loanId: LoanId, source: RepaymentSource, idempotencyKey: String): Uni<LoanRepayment?> =
        findOne("r.loanId = :loan AND r.source = :source AND r.idempotencyKey = :key") {
            it.setParameter("loan", loanId.value).setParameter("source", source).setParameter("key", idempotencyKey)
        }

    override fun findPending(loanId: LoanId): Uni<LoanRepayment?> = findOne("r.loanId = :loan AND r.status = :status") {
        it.setParameter("loan", loanId.value).setParameter("status", RepaymentStatus.PENDING)
    }

    private fun findOne(
        where: String,
        bind: (Mutiny.SelectionQuery<LoanRepaymentEntity>) -> Mutiny.SelectionQuery<LoanRepaymentEntity>,
    ): Uni<LoanRepayment?> = sf.withSession { s ->
        bind(s.createQuery("FROM LoanRepaymentEntity r WHERE $where", LoanRepaymentEntity::class.java))
            .singleResultOrNull
            .flatMap { found ->
                if (found == null) {
                    Uni.createFrom().nullItem()
                } else {
                    s.createQuery(LINES, LoanRepaymentAllocationEntity::class.java)
                        .setParameter("id", found.id).resultList
                        .map { lines -> found.toDomain(lines) }
                }
            }
    }

    override fun countRefusedFor(installmentId: UUID): Uni<Long> = sf.withSession { s ->
        s.createQuery(COUNT_REFUSED, Long::class.javaObjectType)
            .setParameter("installment", installmentId).setParameter("refused", RepaymentStatus.REFUSED)
            .singleResult
    }

    override fun startDebit(id: UUID, accountId: UUID): Uni<UUID?> = sf.withTransaction { s ->
        s.createMutationQuery(START_DEBIT).setParameter("id", id).setParameter("account", accountId)
            .setParameter("pending", RepaymentStatus.PENDING).executeUpdate()
            .flatMap { changed ->
                if (changed == 0) {
                    Uni.createFrom().nullItem()
                } else {
                    // A scalar read, so an entity this session already holds cannot answer with its old state.
                    s.createQuery(BOUND_ACCOUNT, UUID::class.java).setParameter("id", id).singleResultOrNull
                }
            }
    }

    override fun confirmDebit(id: UUID, at: OffsetDateTime): Uni<Int> = sf.withTransaction { s ->
        s.createMutationQuery(CONFIRM_DEBIT).setParameter("id", id).setParameter("at", at)
            .setParameter("pending", RepaymentStatus.PENDING).executeUpdate()
    }

    override fun complete(id: UUID, at: OffsetDateTime): Uni<Int> = sf.withTransaction { s ->
        s.createMutationQuery(COMPLETE).setParameter("id", id).setParameter("at", at)
            .setParameter("completed", RepaymentStatus.COMPLETED).setParameter("pending", RepaymentStatus.PENDING)
            .executeUpdate()
    }

    override fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, maxDebitAttempts: Int): Uni<Int> =
        sf.withTransaction { s ->
            s.createMutationQuery(REFUSE)
                .setParameter("id", id).setParameter("at", at).setParameter("attempts", maxDebitAttempts)
                .setParameter("code", code).setParameter("reason", reason.take(MAX_REASON))
                .setParameter("refused", RepaymentStatus.REFUSED).setParameter("pending", RepaymentStatus.PENDING)
                .executeUpdate()
        }

    override fun claimForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanRepayment>> =
        sf.withTransaction { s ->
            s.createNativeQuery(CLAIM, UUID::class.java)
                .setParameter("now", now).setParameter("next", next).setParameter("limit", limit).resultList
        }.flatMap { ids ->
            Multi.createFrom().iterable(ids).onItem().transformToUniAndConcatenate { findById(it) }
                .collect().asList()
        }.map { it.filterNotNull() }

    override fun pendingBacklog(): Uni<PendingRepayments> = sf.withSession { s ->
        s.createQuery(BACKLOG, Array<Any?>::class.java).setParameter("pending", RepaymentStatus.PENDING).singleResult
    }.map { PendingRepayments(it[0] as Long, it[1]?.let { oldest -> oldest as OffsetDateTime }) }

    override fun startVoid(loanId: LoanId, voidRequestId: UUID, at: OffsetDateTime): Uni<Unit> =
        sf.withTransaction { s ->
            s.createNativeQuery<Int>(START_VOID).setParameter("loan", loanId.value)
                .setParameter("request", voidRequestId).setParameter("at", at).executeUpdate()
        }.replaceWith(Unit)

    override fun voidsStarted(loanIds: Collection<UUID>): Uni<Set<UUID>> = if (loanIds.isEmpty()) {
        Uni.createFrom().item(emptySet())
    } else {
        sf.withSession { s ->
            s.createQuery("SELECT v.loanId FROM LoanLedgerVoidEntity v WHERE v.loanId IN :loans", UUID::class.java)
                .setParameter("loans", loanIds).resultList
        }.map { it.toSet() }
    }

    override fun findOpenExit(loanId: LoanId): Uni<LoanExit?> = sf.withSession { s ->
        s.createQuery(OPEN_EXIT, LoanExitEntity::class.java).setParameter("loan", loanId.value).singleResultOrNull
    }.map { it?.toDomain() }

    override fun startExit(exit: LoanExit): Uni<LoanExit> = sf.withTransaction { s ->
        s.persist(exit.toEntity()).flatMap { s.flush() }.replaceWith(exit)
    }

    override fun completeExit(loanId: LoanId, at: OffsetDateTime): Uni<Int> = sf.withTransaction { s ->
        s.createMutationQuery(COMPLETE_EXIT).setParameter("loan", loanId.value).setParameter("at", at).executeUpdate()
    }

    override fun isDisbursementConfirmed(loanId: LoanId): Uni<Boolean> = sf.withSession { s ->
        s.createNativeQuery(RECEIPT, java.lang.Long::class.java).setParameter("loan", loanId.value).singleResult
    }.map { it.toLong() > 0 }

    override fun findCashDebit(loanId: LoanId): Uni<CashDebit?> = sf.withSession { s ->
        s.find(LoanExitEntity::class.java, loanId.value)
    }.map { row ->
        row?.takeIf { it.completedAt == null }?.let { exit ->
            val account = exit.cashDebitAccountId
            val nonce = exit.cashDebitNonce
            if (account == null || nonce == null) null else CashDebit(account, nonce)
        }
    }

    override fun startCashDebit(loanId: LoanId, accountId: UUID): Uni<CashDebit?> = sf.withTransaction { s ->
        s.createMutationQuery(BIND_CASH_ACCOUNT)
            .setParameter("loan", loanId.value).setParameter("account", accountId)
            .setParameter("nonce", Ids.randomId()).executeUpdate()
            .flatMap { s.find(LoanExitEntity::class.java, loanId.value) }
    }.map { row ->
        row?.takeIf { it.completedAt == null }
            ?.let { CashDebit(checkNotNull(it.cashDebitAccountId), checkNotNull(it.cashDebitNonce)) }
    }

    override fun refuseCashDebit(loanId: LoanId, nonce: UUID, nextRecoveryAt: OffsetDateTime): Uni<Int> =
        sf.withTransaction { s ->
            s.createMutationQuery(REFUSE_CASH_DEBIT)
                .setParameter("loan", loanId.value).setParameter("nonce", nonce)
                .setParameter("next", nextRecoveryAt).executeUpdate()
        }

    override fun claimExitsForRecovery(now: OffsetDateTime, next: OffsetDateTime, limit: Int): Uni<List<LoanExit>> =
        sf.withTransaction { s ->
            s.createNativeQuery(CLAIM_EXITS, UUID::class.java)
                .setParameter("now", now).setParameter("next", next).setParameter("limit", limit).resultList
        }.flatMap { ids ->
            Multi.createFrom().iterable(ids).onItem().transformToUniAndConcatenate { findOpenExit(LoanId(it)) }
                .collect().asList()
        }.map { it.filterNotNull() }

    override fun openExitBacklog(): Uni<PendingRepayments> = sf.withSession { s ->
        s.createQuery(EXIT_BACKLOG, Array<Any?>::class.java).singleResult
    }.map { PendingRepayments(it[0] as Long, it[1]?.let { oldest -> oldest as OffsetDateTime }) }

    override fun settledOn(loanIds: Collection<UUID>, asOf: LocalDate): Uni<Map<UUID, SettledAmounts>> =
        if (loanIds.isEmpty()) {
            Uni.createFrom().item(emptyMap())
        } else {
            sf.withSession { s ->
                s.createQuery(SETTLED, Array<Any>::class.java)
                    .setParameter("loans", loanIds).setParameter("completed", RepaymentStatus.COMPLETED)
                    .setParameter("before", asOf.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC))
                    .resultList
            }.map { rows ->
                rows.groupBy { it[0] as UUID }.mapValues { (_, parts) ->
                    val currency = parts.first()[1].toString().trim()
                    fun total(component: RepaymentComponent) = Money.of(
                        parts.filter { it[2] == component }.fold(BigDecimal("0.00")) { sum, p ->
                            sum + p[SETTLED_AMOUNT] as BigDecimal
                        },
                        currency,
                    )
                    SettledAmounts(total(RepaymentComponent.PRINCIPAL), total(RepaymentComponent.INTEREST))
                }
            }
        }

    override fun settledAfter(loanId: LoanId, since: OffsetDateTime): Uni<Map<RepaymentComponent, BigDecimal>> =
        sf.withSession { s ->
            s.createQuery(SETTLED_AFTER, Array<Any>::class.java)
                .setParameter("loan", loanId.value).setParameter("since", since)
                .setParameter("completed", RepaymentStatus.COMPLETED).resultList
        }.map { rows -> rows.associate { it[0] as RepaymentComponent to it[1] as BigDecimal } }

    override fun loansWithRepayments(loanIds: Collection<UUID>): Uni<Set<UUID>> = if (loanIds.isEmpty()) {
        Uni.createFrom().item(emptySet())
    } else {
        sf.withSession { s ->
            s.createQuery(LOANS_WITH_REPAYMENTS, UUID::class.java)
                .setParameter("loans", loanIds).setParameter("refused", RepaymentStatus.REFUSED).resultList
        }.map { it.toSet() }
    }

    private companion object {
        const val MAX_REASON = 512
        const val SETTLED_AMOUNT = 3
        const val LINES = "FROM LoanRepaymentAllocationEntity a WHERE a.id.repaymentId = :id ORDER BY a.id.lineNumber"
        const val COUNT_REFUSED = "SELECT count(r) FROM LoanRepaymentEntity r " +
            "WHERE r.targetInstallmentId = :installment AND r.status = :refused"
        const val START_DEBIT = "UPDATE LoanRepaymentEntity SET debitAttempts = debitAttempts + 1, " +
            "debitAccountId = coalesce(debitAccountId, :account) " +
            "WHERE id = :id AND status = :pending AND debitConfirmedAt IS NULL"
        const val BOUND_ACCOUNT = "SELECT r.debitAccountId FROM LoanRepaymentEntity r WHERE r.id = :id"
        const val CONFIRM_DEBIT = "UPDATE LoanRepaymentEntity SET debitConfirmedAt = :at " +
            "WHERE id = :id AND status = :pending AND debitConfirmedAt IS NULL"
        const val COMPLETE = "UPDATE LoanRepaymentEntity SET status = :completed, finishedAt = :at " +
            "WHERE id = :id AND status = :pending"
        const val REFUSE = "UPDATE LoanRepaymentEntity SET status = :refused, finishedAt = :at, " +
            "refusalCode = :code, refusalReason = :reason WHERE id = :id AND status = :pending " +
            "AND debitConfirmedAt IS NULL AND debitAttempts <= :attempts"
        const val CLAIM = """
            UPDATE loan_repayment SET next_recovery_at = :next WHERE id IN (
                SELECT id FROM loan_repayment WHERE status = 'PENDING' AND next_recovery_at <= :now
                ORDER BY next_recovery_at LIMIT :limit FOR UPDATE SKIP LOCKED
            ) RETURNING id
        """
        const val BACKLOG = "SELECT count(r), min(r.requestedAt) FROM LoanRepaymentEntity r WHERE r.status = :pending"
        const val START_VOID = "INSERT INTO loan_ledger_void (loan_id, void_request_id, started_at) " +
            "VALUES (:loan, :request, :at) ON CONFLICT (loan_id) DO NOTHING"
        const val OPEN_EXIT = "FROM LoanExitEntity e WHERE e.loanId = :loan AND e.completedAt IS NULL"
        const val COMPLETE_EXIT = "UPDATE LoanExitEntity SET completedAt = :at " +
            "WHERE loanId = :loan AND completedAt IS NULL"
        const val RECEIPT = "SELECT count(*) FROM loan_disbursement_receipt WHERE loan_id = :loan"
        const val BIND_CASH_ACCOUNT = "UPDATE LoanExitEntity e " +
            "SET e.cashDebitAccountId = coalesce(e.cashDebitAccountId, :account), " +
            "e.cashDebitNonce = coalesce(e.cashDebitNonce, :nonce) " +
            "WHERE e.loanId = :loan AND e.completedAt IS NULL"
        const val REFUSE_CASH_DEBIT = "UPDATE LoanExitEntity e " +
            "SET e.cashDebitNonce = null, e.cashDebitAccountId = null, " +
            "e.nextRecoveryAt = :next " +
            "WHERE e.loanId = :loan AND e.completedAt IS NULL AND e.cashDebitNonce = :nonce"
        const val CLAIM_EXITS = """
            UPDATE loan_exit SET next_recovery_at = :next WHERE loan_id IN (
                SELECT loan_id FROM loan_exit WHERE completed_at IS NULL AND next_recovery_at <= :now
                ORDER BY next_recovery_at LIMIT :limit FOR UPDATE SKIP LOCKED
            ) RETURNING loan_id
        """
        const val EXIT_BACKLOG = "SELECT count(e), min(e.requestedAt) FROM LoanExitEntity e WHERE e.completedAt IS NULL"
        const val SETTLED = "SELECT a.installmentId, r.currency, a.component, a.amount " +
            "FROM LoanRepaymentAllocationEntity a, LoanRepaymentEntity r WHERE r.id = a.id.repaymentId " +
            "AND r.loanId IN :loans AND r.status = :completed AND r.finishedAt < :before"
        const val SETTLED_AFTER = "SELECT a.component, sum(a.amount) " +
            "FROM LoanRepaymentAllocationEntity a, LoanRepaymentEntity r WHERE r.id = a.id.repaymentId " +
            "AND r.loanId = :loan AND r.status = :completed AND r.finishedAt > :since GROUP BY a.component"
        const val LOANS_WITH_REPAYMENTS = "SELECT DISTINCT r.loanId FROM LoanRepaymentEntity r " +
            "WHERE r.loanId IN :loans AND r.status <> :refused"
    }
}

private fun LoanRepayment.toEntity() = LoanRepaymentEntity().also {
    it.id = id
    it.loanId = loanId.value
    it.source = source
    it.idempotencyKey = idempotencyKey
    it.targetInstallmentId = targetInstallmentId
    it.amount = amount.amount
    it.currency = amount.currency.code
    it.allocationOrder = allocationOrder.toColumn()
    it.debitReference = debitReference
    it.businessDate = businessDate
    it.requestedBy = requestedBy
    it.requestedAt = requestedAt
    it.status = status
    it.synthetic = synthetic
    it.nextRecoveryAt = requestedAt.plus(LoanRepaymentRepository.RECOVERY_DELAY)
}

private fun LoanRepayment.lineEntities() = lines.mapIndexed { index, line ->
    LoanRepaymentAllocationEntity().also {
        it.id = LoanRepaymentLineId(id, index + 1)
        it.installmentId = line.allocated.installmentId
        it.installmentNumber = line.allocated.installmentNumber
        it.component = line.allocated.component
        it.amount = line.allocated.amount.amount
        it.postingReference = line.postingReference
    }
}

private fun LoanRepaymentEntity.toDomain(lines: List<LoanRepaymentAllocationEntity>) = LoanRepayment(
    id = id,
    loanId = LoanId(loanId),
    source = source,
    idempotencyKey = idempotencyKey,
    targetInstallmentId = targetInstallmentId,
    amount = Money.of(amount, currency),
    allocationOrder = allocationOrder.toAllocationOrder(),
    lines = lines.map { line ->
        RepaymentLine(
            AllocatedComponent(
                line.installmentId,
                line.installmentNumber,
                line.component,
                Money.of(line.amount, currency),
            ),
            line.postingReference,
        )
    },
    debitReference = debitReference,
    businessDate = businessDate,
    requestedBy = requestedBy,
    requestedAt = requestedAt,
    status = status,
    debitAccountId = debitAccountId,
    debitConfirmedAt = debitConfirmedAt,
    synthetic = synthetic,
    finishedAt = finishedAt,
    refusalCode = refusalCode,
    refusalReason = refusalReason,
)

private fun LoanExit.toEntity() = LoanExitEntity().also {
    it.loanId = loanId.value
    it.kind = kind
    it.settlementQuoteId = quoteId
    it.currency = principal.amount.currency.code
    it.principalAmount = principal.amount.amount
    it.principalReference = principal.postingReference
    it.chargeAmount = charge.amount.amount
    it.chargeReference = charge.postingReference
    it.businessDate = businessDate
    it.requestedBy = requestedBy
    it.requestedAt = requestedAt
    it.synthetic = synthetic
    it.nextRecoveryAt = requestedAt.plus(LoanRepaymentRepository.RECOVERY_DELAY)
}

private fun LoanExitEntity.toDomain() = LoanExit(
    loanId = LoanId(loanId),
    kind = kind,
    quoteId = settlementQuoteId,
    principal = LoanExitPart(Money.of(principalAmount, currency), principalReference),
    charge = LoanExitPart(Money.of(chargeAmount, currency), chargeReference),
    businessDate = businessDate,
    requestedBy = requestedBy,
    requestedAt = requestedAt,
    synthetic = synthetic,
    completedAt = completedAt,
)
