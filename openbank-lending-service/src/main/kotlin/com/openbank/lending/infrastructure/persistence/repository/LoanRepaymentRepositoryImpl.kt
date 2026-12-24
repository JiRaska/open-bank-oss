// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.lending.infrastructure.persistence.repository

import com.openbank.lending.application.port.out.LoanRepaymentRepository
import com.openbank.lending.domain.model.AllocatedComponent
import com.openbank.lending.domain.model.LoanRepayment
import com.openbank.lending.domain.model.RepaymentComponent
import com.openbank.lending.domain.model.RepaymentLine
import com.openbank.lending.domain.model.RepaymentSource
import com.openbank.lending.domain.model.RepaymentStatus
import com.openbank.lending.domain.model.SettledAmounts
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentAllocationEntity
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentEntity
import com.openbank.lending.infrastructure.persistence.entity.LoanRepaymentLineId
import com.openbank.lending.infrastructure.persistence.mapper.toAllocationOrder
import com.openbank.lending.infrastructure.persistence.mapper.toColumn
import com.openbank.libs.domain.identifiers.LoanId
import com.openbank.libs.domain.money.Money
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
        s.persist(repayment.toEntity())
            .flatMap { s.persistAll(*repayment.lineEntities().toTypedArray()) }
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

    override fun bindDebitAccount(id: UUID, accountId: UUID): Uni<UUID> = sf.withTransaction { s ->
        s.createMutationQuery(BIND).setParameter("id", id).setParameter("account", accountId)
            .setParameter("pending", RepaymentStatus.PENDING).executeUpdate()
            // A scalar read, so an entity this session already holds cannot answer with its old state.
            .flatMap {
                s.createQuery("SELECT r.debitAccountId FROM LoanRepaymentEntity r WHERE r.id = :id", UUID::class.java)
                    .setParameter("id", id).singleResultOrNull
            }
            .map { bound -> checkNotNull(bound) { "Repayment $id ended before an account was bound" } }
    }

    override fun complete(id: UUID, at: OffsetDateTime): Uni<Int> = sf.withTransaction { s ->
        s.createMutationQuery(COMPLETE).setParameter("id", id).setParameter("at", at)
            .setParameter("completed", RepaymentStatus.COMPLETED).setParameter("pending", RepaymentStatus.PENDING)
            .executeUpdate()
    }

    override fun refuse(id: UUID, code: String, reason: String, at: OffsetDateTime, beforeDebit: Boolean): Uni<Int> =
        sf.withTransaction { s ->
            s.createMutationQuery(if (beforeDebit) "$REFUSE AND debitAccountId IS NULL" else REFUSE)
                .setParameter("id", id).setParameter("at", at)
                .setParameter("code", code).setParameter("reason", reason.take(MAX_REASON))
                .setParameter("refused", RepaymentStatus.REFUSED).setParameter("pending", RepaymentStatus.PENDING)
                .executeUpdate()
        }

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

    override fun totalCompletedAfter(loanId: LoanId, since: OffsetDateTime): Uni<BigDecimal> = sf.withSession { s ->
        s.createQuery(TOTAL_AFTER, BigDecimal::class.java)
            .setParameter("loan", loanId.value).setParameter("since", since)
            .setParameter("completed", RepaymentStatus.COMPLETED).singleResultOrNull
    }.map { it ?: BigDecimal.ZERO }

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
        const val BIND = "UPDATE LoanRepaymentEntity SET debitAccountId = :account " +
            "WHERE id = :id AND status = :pending AND debitAccountId IS NULL"
        const val COMPLETE = "UPDATE LoanRepaymentEntity SET status = :completed, finishedAt = :at " +
            "WHERE id = :id AND status = :pending"
        const val REFUSE = "UPDATE LoanRepaymentEntity SET status = :refused, finishedAt = :at, " +
            "refusalCode = :code, refusalReason = :reason WHERE id = :id AND status = :pending"
        const val SETTLED = "SELECT a.installmentId, r.currency, a.component, a.amount " +
            "FROM LoanRepaymentAllocationEntity a, LoanRepaymentEntity r WHERE r.id = a.id.repaymentId " +
            "AND r.loanId IN :loans AND r.status = :completed AND r.finishedAt < :before"
        const val TOTAL_AFTER = "SELECT sum(r.amount) FROM LoanRepaymentEntity r " +
            "WHERE r.loanId = :loan AND r.status = :completed AND r.finishedAt > :since"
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
    finishedAt = finishedAt,
    refusalCode = refusalCode,
    refusalReason = refusalReason,
)
