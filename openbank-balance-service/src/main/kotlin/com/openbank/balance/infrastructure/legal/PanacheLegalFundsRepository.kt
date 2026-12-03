// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.AttachmentState
import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.PocketLegalState
import com.openbank.balance.application.port.out.ReserveResult
import com.openbank.balance.application.port.out.VoidOutcome
import com.openbank.balance.domain.legal.ProtectedAccountSelection
import com.openbank.balance.domain.legal.ProtectedAllowance
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * Disbursements from attached pockets. Every decision runs under the debtor's advisory lock
 * ([LegalFundsSql.lock]), so a decision and the record it inserts are atomic with respect to
 * every other decision about that debtor.
 */
@ApplicationScoped
class PanacheLegalFundsRepository : LegalFundsRepository {

    override suspend fun reserve(
        accountId: UUID,
        currency: String,
        transactionId: UUID,
        balanceVersion: Long,
        selection: Map<UUID, BigDecimal>,
        decide: (PocketLegalState) -> Disbursement?,
        refusal: (PocketLegalState) -> String,
    ): ReserveResult = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            LegalFundsSql.debtorOf(s, accountId, currency).flatMap { debtor ->
                if (debtor == null) {
                    val empty = PocketLegalState(accountId, currency, emptyList(), null, BigDecimal.ZERO, null)
                    Uni.createFrom().item<ReserveResult>(ReserveResult.Refused(refusal(empty)))
                } else {
                    LegalFundsSql.lock(s, debtor).flatMap {
                        reserveLocked(
                            s,
                            Pocket(debtor, accountId, currency),
                            transactionId,
                            balanceVersion,
                            selection,
                            decide,
                            refusal,
                        )
                    }
                }
            }
        }
    }.awaitSuspending()

    private data class Pocket(val debtor: UUID, val accountId: UUID, val currency: String)

    // The decision's inputs travel together through one locked transaction; a holder type would
    // only rename them.
    @Suppress("LongParameterList")
    private fun reserveLocked(
        s: Mutiny.Session,
        pocket: Pocket,
        transactionId: UUID,
        balanceVersion: Long,
        selection: Map<UUID, BigDecimal>,
        decide: (PocketLegalState) -> Disbursement?,
        refusal: (PocketLegalState) -> String,
    ): Uni<ReserveResult> = s.createNativeQuery<Any>(
        "SELECT version FROM balances WHERE account_id = :a AND currency = :c",
    ).setParameter("a", pocket.accountId).setParameter("c", pocket.currency).resultList.flatMap { versions ->
        val version = (versions.firstOrNull() as? Number)?.toLong()
        if (version != balanceVersion) return@flatMap Uni.createFrom().item<ReserveResult>(ReserveResult.Stale)
        LegalFundsSql.disbursement(s, transactionId).flatMap { existing ->
            if (existing != null) return@flatMap Uni.createFrom().item<ReserveResult>(ReserveResult.Replayed(existing))
            LegalFundsSql.openAllowance(s, pocket.debtor, pocket.currency)
                .flatMap { id -> if (id == null) Uni.createFrom().nullItem() else select(s, id, selection) }
                .flatMap { allowance -> state(s, pocket, allowance) }
                .flatMap { state ->
                    val decided = decide(state)
                    if (decided == null) {
                        Uni.createFrom().item<ReserveResult>(ReserveResult.Refused(refusal(state)))
                    } else {
                        insert(s, decided).replaceWith<ReserveResult>(ReserveResult.Reserved(decided))
                    }
                }
        }
    }

    /** s.304b(1) sentence 2: fix the allowance account on first use, under the debtor lock. */
    private fun select(s: Mutiny.Session, id: UUID, selection: Map<UUID, BigDecimal>): Uni<ProtectedAllowance?> =
        LegalFundsSql.allowance(s, id).flatMap { current ->
            if (current.accountId != null || selection.isEmpty()) {
                Uni.createFrom().item(current)
            } else {
                val chosen = ProtectedAccountSelection.select(selection)
                s.createNativeQuery<Any>(
                    "UPDATE balance_protected_allowance SET account_id = :a WHERE allowance_id = :id",
                )
                    .setParameter("a", chosen).setParameter("id", id).executeUpdate()
                    .replaceWith(current.copy(accountId = chosen))
            }
        }

    // Column positions of the SELECT below.
    @Suppress("MagicNumber")
    private fun state(s: Mutiny.Session, pocket: Pocket, allowance: ProtectedAllowance?): Uni<PocketLegalState> =
        s.createNativeQuery<Array<Any?>>(
            "SELECT CAST(p.proceedings_id AS text), CAST(p.delivered_on AS text), CAST(p.claim_due_on AS text), " +
                "CAST(p.legal_force_notice_on AS text), p.claim_amount, " +
                "COALESCE((SELECT SUM(d.amount) FROM balance_legal_disbursement d " +
                "WHERE d.proceedings_id = p.proceedings_id AND d.status <> 'VOID'), 0), " +
                "COALESCE((SELECT SUM(d.amount) FROM balance_legal_disbursement d WHERE d.proceedings_id = " +
                "p.proceedings_id " +
                "AND d.account_id = :a AND d.currency = :c AND d.status <> 'VOID'), 0), " +
                "CAST(p.creditor_account_id AS text) " +
                "FROM balance_legal_proceedings p JOIN balance_legal_attached_account a ON a.proceedings_id = " +
                "p.proceedings_id " +
                "WHERE a.account_id = :a AND a.currency = :c AND NOT p.ended ORDER BY p.delivered_on, p.proceedings_id",
        ).setParameter("a", pocket.accountId).setParameter("c", pocket.currency).resultList.flatMap { rows ->
            val attachments = rows.map {
                AttachmentState(
                    proceedingsId = UUID.fromString(it[0] as String),
                    deliveredOn = LocalDate.parse(it[1] as String),
                    claimDueOn = (it[2] as? String)?.let(LocalDate::parse),
                    legalForceNoticeOn = (it[3] as? String)?.let(LocalDate::parse),
                    claim = it[4] as BigDecimal,
                    remittedTotal = it[5] as BigDecimal,
                    remittedHere = it[6] as BigDecimal,
                    creditorAccountId = (it[7] as? String)?.let(UUID::fromString),
                )
            }
            s.createNativeQuery<Any>(
                "SELECT COALESCE(SUM(amount), 0) FROM balance_legal_disbursement " +
                    "WHERE account_id = :a AND currency = :c AND status = 'RESERVING'",
            ).setParameter("a", pocket.accountId).setParameter("c", pocket.currency).singleResult.map { reserving ->
                PocketLegalState(
                    pocket.accountId,
                    pocket.currency,
                    attachments,
                    allowance,
                    reserving as BigDecimal,
                    null,
                )
            }
        }

    private fun insert(s: Mutiny.Session, d: Disbursement): Uni<Int> = s.createNativeQuery<Any>(
        "INSERT INTO balance_legal_disbursement (transaction_id, kind, account_id, currency, amount, allowance_id, " +
            "from_allowance, proceedings_id, reservation_ref, status, posting_sha256, actor, posting_canonical) " +
            "VALUES (:t, :k, :a, :c, :amount, CAST(CAST(:allowance AS text) AS uuid), :fromAllowance, " +
            "CAST(CAST(:proceedings AS text) AS uuid), :ref, 'RESERVING', :sha, :actor, :canonical)",
    ).setParameter("t", d.transactionId).setParameter("k", d.kind.name).setParameter("a", d.accountId)
        .setParameter(
            "c",
            d.currency,
        ).setParameter("amount", d.amount).setParameter("allowance", d.allowanceId?.toString())
        .setParameter("fromAllowance", d.fromAllowance).setParameter("proceedings", d.proceedingsId?.toString())
        .setParameter("ref", d.reservationRef).setParameter("sha", d.postingSha256).setParameter("actor", d.actor)
        .setParameter("canonical", d.postingCanonical).executeUpdate()

    override suspend fun advance(transactionId: UUID, status: DisbursementStatus, permitExpiresAt: Instant?) {
        require((permitExpiresAt != null) == (status == DisbursementStatus.PERMITTED)) { "permit expiry iff PERMITTED" }
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "UPDATE balance_legal_disbursement SET status = :s, updated_at = now(), " +
                        "permit_expires_at = CAST(CAST(:exp AS text) AS timestamptz) " +
                        "WHERE transaction_id = :t AND status <> :s AND status NOT IN ('VOID', 'PERMITTED')",
                ).setParameter("s", status.name).setParameter("t", transactionId)
                    .setParameter("exp", permitExpiresAt?.toString()).executeUpdate()
            }
        }.awaitSuspending()
    }

    override suspend fun overdueUnbooked(cutoff: Instant, permitTtlSeconds: Long): List<Disbursement> =
        Panache.withSession {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Array<Any?>>(
                    "SELECT ${LegalFundsSql.COLUMNS} FROM balance_legal_disbursement d WHERE d.status IN ('HELD', " +
                        "'PERMITTED') " +
                        "AND COALESCE(d.permit_expires_at, d.created_at + make_interval(secs => :ttl)) < :cut " +
                        "AND NOT EXISTS (SELECT 1 FROM balance_holds h WHERE h.reference_id = CAST(d.transaction_id " +
                        "AS text) " +
                        "AND h.account_id = d.account_id AND h.released_at IS NOT NULL)",
                ).setParameter("cut", OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC))
                    .setParameter("ttl", permitTtlSeconds.toDouble()).resultList
                    .map { rows -> rows.map(LegalFundsSql::toDisbursement) }
            }
        }.awaitSuspending()

    override suspend fun find(transactionId: UUID): Disbursement? = Panache.withSession {
        Panache.getSession().flatMap { LegalFundsSql.disbursement(it, transactionId) }
    }.awaitSuspending()

    override suspend fun requestVoid(transactionId: UUID, operator: String, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "UPDATE balance_legal_disbursement SET void_requested_by = :op, updated_at = now() " +
                        "WHERE transaction_id = :t AND status = 'PERMITTED' AND void_requested_by IS NULL AND " +
                        "permit_expires_at < :now",
                ).setParameter("op", operator).setParameter("t", transactionId)
                    .setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC)).executeUpdate()
                    .map { if (it == 1) VoidOutcome.REQUESTED else VoidOutcome.NOT_ELIGIBLE }
            }
        }.awaitSuspending()

    override suspend fun approveVoid(transactionId: UUID, operator: String, now: Instant): VoidOutcome =
        Panache.withTransaction {
            Panache.getSession().flatMap { s ->
                s.createNativeQuery<Any>(
                    "SELECT void_requested_by FROM balance_legal_disbursement WHERE transaction_id = :t AND status = " +
                        "'PERMITTED' " +
                        "AND void_requested_by IS NOT NULL AND permit_expires_at < :now FOR UPDATE",
                ).setParameter("t", transactionId).setParameter("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .resultList.flatMap { rows ->
                        val maker = rows.firstOrNull() as? String
                        when {
                            maker == null -> Uni.createFrom().item(VoidOutcome.NOT_ELIGIBLE)
                            maker == operator -> Uni.createFrom().item(VoidOutcome.SAME_OPERATOR)
                            else -> s.createNativeQuery<Any>(
                                "UPDATE balance_legal_disbursement SET status = 'VOID', void_approved_by = :op, " +
                                    "updated_at = now() WHERE transaction_id = :t",
                            ).setParameter("op", operator).setParameter("t", transactionId).executeUpdate()
                                .replaceWith(VoidOutcome.VOIDED)
                        }
                    }
            }
        }.awaitSuspending()
}
