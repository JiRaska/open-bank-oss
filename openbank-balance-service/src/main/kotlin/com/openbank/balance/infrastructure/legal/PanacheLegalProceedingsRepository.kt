// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.AllowanceCandidates
import com.openbank.balance.application.port.out.LegalProceedingsRepository
import com.openbank.balance.application.port.out.ProceedingsOutcome
import com.openbank.balance.application.port.out.ProceedingsSnapshot
import com.openbank.balance.domain.legal.ProtectedAmount
import com.openbank.libs.domain.identifiers.Ids
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/** Proceedings snapshots and the s.304b allowance they open or join. */
@ApplicationScoped
class PanacheLegalProceedingsRepository : LegalProceedingsRepository {

    override suspend fun applyProceedings(
        snapshot: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> ProtectedAmount,
    ): ProceedingsOutcome = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            LegalFundsSql.lockPockets(s, snapshot.accountIds, snapshot.currency)
                .flatMap { LegalFundsSql.lock(s, snapshot.debtorPartyId) }
                .flatMap { otherDebtorAttached(s, snapshot) }
                .flatMap { conflict ->
                    if (conflict) {
                        Uni.createFrom().item(
                            ProceedingsOutcome.CONFLICT,
                        )
                    } else {
                        applyLocked(s, snapshot, allowanceAmount)
                    }
                }
        }
    }.awaitSuspending()

    private fun applyLocked(
        s: Mutiny.Session,
        snapshot: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> ProtectedAmount,
    ): Uni<ProceedingsOutcome> = s.createNativeQuery<Array<Any?>>(
        "SELECT revision, CAST(debtor_party_id AS text), currency, CAST(delivered_on AS text) " +
            "FROM balance_legal_proceedings WHERE proceedings_id = :id",
    ).setParameter("id", snapshot.proceedingsId).resultList.flatMap { rows ->
        val row = rows.firstOrNull()
        when {
            row == null -> insertProceedings(s, snapshot, allowanceAmount)
            (row[0] as Number).toLong() >= snapshot.revision -> Uni.createFrom().item(ProceedingsOutcome.STALE)
            row[1] != snapshot.debtorPartyId.toString() ||
                row[2] != snapshot.currency ||
                row[CONFLICT_DELIVERED] != snapshot.deliveredOn.toString() -> Uni.createFrom().item(
                ProceedingsOutcome.CONFLICT,
            )
            else -> updateProceedings(s, snapshot)
        }
    }

    /** Joint accounts are not offered: one active debtor per pocket keeps the per-debtor lock sufficient. */
    private fun otherDebtorAttached(s: Mutiny.Session, p: ProceedingsSnapshot): Uni<Boolean> = s.createNativeQuery<Any>(
        "SELECT count(*) FROM balance_legal_attached_account a JOIN balance_legal_proceedings p " +
            "ON p.proceedings_id = a.proceedings_id WHERE a.account_id IN (:ids) AND a.currency = :c " +
            "AND NOT p.ended AND p.debtor_party_id <> :d",
    ).setParameter("ids", p.accountIds.toList()).setParameter("c", p.currency).setParameter("d", p.debtorPartyId)
        .singleResult.map { (it as Number).toLong() > 0 }

    private fun insertProceedings(
        s: Mutiny.Session,
        p: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> ProtectedAmount,
    ): Uni<ProceedingsOutcome> = LegalFundsSql.openAllowance(s, p.debtorPartyId, p.currency).flatMap { open ->
        if (open != null) {
            Uni.createFrom().item(open)
        } else {
            Uni.createFrom().item { allowanceAmount(p.deliveredOn) }.flatMap { amount ->
                val id = Ids.newId()
                s.createNativeQuery<Any>(
                    "INSERT INTO balance_protected_allowance (allowance_id, debtor_party_id, currency, amount, " +
                        "parameter_date, " +
                        "parameter_provisional) VALUES (:id, :debtor, :c, :amount, :date, :provisional)",
                ).setParameter("id", id).setParameter("debtor", p.debtorPartyId).setParameter("c", p.currency)
                    .setParameter("amount", amount.value).setParameter("date", p.deliveredOn)
                    .setParameter("provisional", amount.provisional).executeUpdate().replaceWith(id)
            }
        }
    }.flatMap { allowanceId ->
        s.createNativeQuery<Any>(
            "INSERT INTO balance_legal_proceedings (proceedings_id, debtor_party_id, currency, delivered_on, " +
                "claim_amount, " +
                "claim_due_on, legal_force_notice_on, ended, allowance_id, revision, creditor_account_id) VALUES " +
                "(:id, :debtor, :c, " +
                ":delivered, :claim, CAST(CAST(:due AS text) AS date), CAST(CAST(:notice AS text) AS date), :ended, " +
                ":allowance, :rev, CAST(CAST(:creditor AS text) AS uuid))",
        ).setParameter("id", p.proceedingsId).setParameter("debtor", p.debtorPartyId).setParameter("c", p.currency)
            .setParameter("delivered", p.deliveredOn).setParameter("claim", p.claimAmount)
            .setParameter("due", p.claimDueOn?.toString()).setParameter("notice", p.legalForceNoticeOn?.toString())
            .setParameter("ended", p.ended).setParameter("allowance", allowanceId).setParameter("rev", p.revision)
            .setParameter("creditor", p.creditorAccountId?.toString())
            .executeUpdate()
    }.flatMap { attach(s, p) }

    private fun updateProceedings(s: Mutiny.Session, p: ProceedingsSnapshot): Uni<ProceedingsOutcome> =
        s.createNativeQuery<Any>(
            "UPDATE balance_legal_proceedings SET claim_amount = :claim, claim_due_on = CAST(CAST(:due AS text) AS " +
                "date), " +
                "legal_force_notice_on = CAST(CAST(:notice AS text) AS date), ended = (ended OR :ended), revision = " +
                ":rev, " +
                "creditor_account_id = COALESCE(creditor_account_id, CAST(CAST(:creditor AS text) AS uuid)), " +
                "updated_at = now() WHERE proceedings_id = :id",
        ).setParameter("claim", p.claimAmount).setParameter("due", p.claimDueOn?.toString())
            .setParameter("notice", p.legalForceNoticeOn?.toString()).setParameter("ended", p.ended)
            .setParameter("rev", p.revision).setParameter("id", p.proceedingsId)
            .setParameter("creditor", p.creditorAccountId?.toString()).executeUpdate()
            .flatMap { attach(s, p) }

    private fun attach(s: Mutiny.Session, p: ProceedingsSnapshot): Uni<ProceedingsOutcome> =
        p.accountIds.sorted().fold(Uni.createFrom().voidItem()) { chain, account ->
            chain.flatMap {
                s.createNativeQuery<Any>(
                    "INSERT INTO balance_legal_attached_account (proceedings_id, account_id, currency) " +
                        "VALUES (:p, :a, :c) ON CONFLICT DO NOTHING",
                ).setParameter("p", p.proceedingsId).setParameter("a", account).setParameter("c", p.currency)
                    .executeUpdate().replaceWithVoid()
            }
        }.replaceWith(ProceedingsOutcome.APPLIED)

    override suspend fun allowanceFor(accountId: UUID, currency: String): AllowanceCandidates? = Panache.withSession {
        Panache.getSession().flatMap { s ->
            LegalFundsSql.debtorOf(s, accountId, currency).flatMap { debtor ->
                if (debtor == null) {
                    Uni.createFrom().nullItem()
                } else {
                    LegalFundsSql.openAllowance(s, debtor, currency).flatMap { id ->
                        if (id == null) Uni.createFrom().nullItem() else allowanceCandidates(s, id)
                    }
                }
            }
        }
    }.awaitSuspending()

    private fun allowanceCandidates(s: Mutiny.Session, id: UUID): Uni<AllowanceCandidates?> =
        LegalFundsSql.allowance(s, id).flatMap { allowance ->
            s.createNativeQuery<Any>(
                "SELECT DISTINCT CAST(a.account_id AS text) FROM balance_legal_attached_account a " +
                    "JOIN balance_legal_proceedings p ON p.proceedings_id = a.proceedings_id " +
                    "WHERE p.allowance_id = :id AND NOT p.ended AND a.currency = p.currency",
            ).setParameter("id", id).resultList.map { rows ->
                AllowanceCandidates(allowance, rows.map { UUID.fromString(it as String) }.toSet())
            }
        }

    override suspend fun openProvisional(): List<Triple<UUID, LocalDate, BigDecimal>> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Array<Any?>>(
                "SELECT CAST(a.allowance_id AS text), CAST(a.parameter_date AS text), a.amount " +
                    "FROM balance_protected_allowance a WHERE a.parameter_provisional AND EXISTS (" +
                    "SELECT 1 FROM balance_legal_proceedings p WHERE p.allowance_id = a.allowance_id AND NOT p.ended)",
            ).resultList.map { rows ->
                rows.map {
                    Triple(UUID.fromString(it[0] as String), LocalDate.parse(it[1] as String), it[2] as BigDecimal)
                }
            }
        }
    }.awaitSuspending()

    override suspend fun settleProvisional(allowanceId: UUID, amount: BigDecimal) {
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "UPDATE balance_protected_allowance SET amount = GREATEST(amount, :amount), " +
                        "parameter_provisional = FALSE WHERE allowance_id = :id AND parameter_provisional",
                ).setParameter("amount", amount).setParameter("id", allowanceId).executeUpdate()
            }
        }.awaitSuspending()
    }

    private companion object {
        const val CONFLICT_DELIVERED = 3
    }
}
