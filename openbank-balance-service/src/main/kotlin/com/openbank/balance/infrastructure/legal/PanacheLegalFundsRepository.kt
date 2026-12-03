// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.AllowanceCandidates
import com.openbank.balance.application.port.out.AttachmentState
import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.application.port.out.LegalFundsRepository
import com.openbank.balance.application.port.out.PocketLegalState
import com.openbank.balance.application.port.out.ProceedingsOutcome
import com.openbank.balance.application.port.out.ProceedingsSnapshot
import com.openbank.balance.application.port.out.ReserveResult
import com.openbank.balance.domain.legal.ProtectedAccountSelection
import com.openbank.balance.domain.legal.ProtectedAllowance
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import jakarta.enterprise.context.ApplicationScoped
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

/**
 * Native-SQL store for protected funds. Every writer of one debtor's legal state takes the same
 * transaction-scoped advisory lock first, so a decision and the record it inserts are atomic with
 * respect to every other decision about that debtor.
 */
@ApplicationScoped
class PanacheLegalFundsRepository : LegalFundsRepository {

    override suspend fun applyProceedings(
        snapshot: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> BigDecimal,
    ): ProceedingsOutcome = Panache.withTransaction {
        Panache.getSession().flatMap { s ->
            lock(s, snapshot.debtorPartyId).flatMap {
                s.createNativeQuery<Array<Any?>>(
                    "SELECT revision, CAST(debtor_party_id AS text), currency, CAST(delivered_on AS text) " +
                        "FROM balance_legal_proceedings WHERE proceedings_id = :id",
                ).setParameter("id", snapshot.proceedingsId).resultList
            }.flatMap { rows ->
                val row = rows.firstOrNull()
                when {
                    row == null -> insertProceedings(s, snapshot, allowanceAmount)
                    (row[0] as Number).toLong() >= snapshot.revision -> Uni.createFrom().item(ProceedingsOutcome.STALE)
                    row[1] != snapshot.debtorPartyId.toString() || row[2] != snapshot.currency ||
                        row[3] != snapshot.deliveredOn.toString() -> Uni.createFrom().item(ProceedingsOutcome.CONFLICT)
                    else -> updateProceedings(s, snapshot)
                }
            }
        }
    }.awaitSuspending()

    private fun insertProceedings(
        s: Mutiny.Session,
        p: ProceedingsSnapshot,
        allowanceAmount: (LocalDate) -> BigDecimal,
    ): Uni<ProceedingsOutcome> = openAllowance(s, p.debtorPartyId, p.currency).flatMap { open ->
        if (open != null) {
            Uni.createFrom().item(open)
        } else {
            Uni.createFrom().item { allowanceAmount(p.deliveredOn) }.flatMap { amount ->
                val id = UUID.randomUUID()
                s.createNativeQuery<Any>(
                    "INSERT INTO balance_protected_allowance (allowance_id, debtor_party_id, currency, amount, parameter_date) " +
                        "VALUES (:id, :debtor, :c, :amount, :date)",
                ).setParameter("id", id).setParameter("debtor", p.debtorPartyId).setParameter("c", p.currency)
                    .setParameter("amount", amount).setParameter("date", p.deliveredOn).executeUpdate().replaceWith(id)
            }
        }
    }.flatMap { allowanceId ->
        s.createNativeQuery<Any>(
            "INSERT INTO balance_legal_proceedings (proceedings_id, debtor_party_id, currency, delivered_on, claim_amount, " +
                "claim_due_on, legal_force_notice_on, ended, allowance_id, revision, creditor_account_id) VALUES (:id, :debtor, :c, " +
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
            "UPDATE balance_legal_proceedings SET claim_amount = :claim, claim_due_on = CAST(CAST(:due AS text) AS date), " +
                "legal_force_notice_on = CAST(CAST(:notice AS text) AS date), ended = (ended OR :ended), revision = :rev, " +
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
            debtorOf(s, accountId, currency).flatMap { debtor ->
                if (debtor == null) {
                    Uni.createFrom().nullItem()
                } else {
                    openAllowance(s, debtor, currency).flatMap { id ->
                        if (id == null) Uni.createFrom().nullItem() else allowanceCandidates(s, id)
                    }
                }
            }
        }
    }.awaitSuspending()

    private fun allowanceCandidates(s: Mutiny.Session, id: UUID): Uni<AllowanceCandidates?> =
        allowance(s, id).flatMap { allowance ->
            s.createNativeQuery<Any>(
                "SELECT DISTINCT CAST(a.account_id AS text) FROM balance_legal_attached_account a " +
                    "JOIN balance_legal_proceedings p ON p.proceedings_id = a.proceedings_id " +
                    "WHERE p.allowance_id = :id AND NOT p.ended AND a.currency = p.currency",
            ).setParameter("id", id).resultList.map { rows ->
                AllowanceCandidates(allowance, rows.map { UUID.fromString(it as String) }.toSet())
            }
        }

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
            debtorOf(s, accountId, currency).flatMap { debtor ->
                if (debtor == null) {
                    val empty = PocketLegalState(accountId, currency, emptyList(), null, BigDecimal.ZERO, null)
                    Uni.createFrom().item<ReserveResult>(ReserveResult.Refused(refusal(empty)))
                } else {
                    lock(s, debtor).flatMap { reserveLocked(s, debtor, accountId, currency, transactionId, balanceVersion, selection, decide, refusal) }
                }
            }
        }
    }.awaitSuspending()

    @Suppress("LongParameterList")
    private fun reserveLocked(
        s: Mutiny.Session,
        debtor: UUID,
        accountId: UUID,
        currency: String,
        transactionId: UUID,
        balanceVersion: Long,
        selection: Map<UUID, BigDecimal>,
        decide: (PocketLegalState) -> Disbursement?,
        refusal: (PocketLegalState) -> String,
    ): Uni<ReserveResult> = s.createNativeQuery<Any>(
        "SELECT version FROM balances WHERE account_id = :a AND currency = :c",
    ).setParameter("a", accountId).setParameter("c", currency).resultList.flatMap { versions ->
        val version = (versions.firstOrNull() as Number?)?.toLong()
        if (version != balanceVersion) return@flatMap Uni.createFrom().item<ReserveResult>(ReserveResult.Stale)
        disbursement(s, transactionId).flatMap { existing ->
            if (existing != null) return@flatMap Uni.createFrom().item<ReserveResult>(ReserveResult.Replayed(existing))
            openAllowance(s, debtor, currency)
                .flatMap { id -> if (id == null) Uni.createFrom().nullItem() else select(s, id, selection) }
                .flatMap { allowance -> state(s, accountId, currency, allowance) }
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
        allowance(s, id).flatMap { current ->
            if (current.accountId != null || selection.isEmpty()) {
                Uni.createFrom().item(current)
            } else {
                val chosen = ProtectedAccountSelection.select(selection)
                s.createNativeQuery<Any>("UPDATE balance_protected_allowance SET account_id = :a WHERE allowance_id = :id")
                    .setParameter("a", chosen).setParameter("id", id).executeUpdate()
                    .replaceWith(current.copy(accountId = chosen))
            }
        }

    private fun state(s: Mutiny.Session, accountId: UUID, currency: String, allowance: ProtectedAllowance?): Uni<PocketLegalState> =
        s.createNativeQuery<Array<Any?>>(
            "SELECT CAST(p.proceedings_id AS text), CAST(p.delivered_on AS text), CAST(p.claim_due_on AS text), " +
                "CAST(p.legal_force_notice_on AS text), p.claim_amount - COALESCE((SELECT SUM(d.amount) " +
                "FROM balance_legal_disbursement d WHERE d.proceedings_id = p.proceedings_id AND d.status <> 'VOID'), 0), " +
                "CAST(p.creditor_account_id AS text) " +
                "FROM balance_legal_proceedings p JOIN balance_legal_attached_account a ON a.proceedings_id = p.proceedings_id " +
                "WHERE a.account_id = :a AND a.currency = :c AND NOT p.ended ORDER BY p.delivered_on, p.proceedings_id",
        ).setParameter("a", accountId).setParameter("c", currency).resultList.flatMap { rows ->
            val attachments = rows.map {
                AttachmentState(
                    proceedingsId = UUID.fromString(it[0] as String),
                    deliveredOn = LocalDate.parse(it[1] as String),
                    claimDueOn = (it[2] as String?)?.let(LocalDate::parse),
                    legalForceNoticeOn = (it[3] as String?)?.let(LocalDate::parse),
                    outstanding = (it[4] as BigDecimal).max(BigDecimal.ZERO),
                    creditorAccountId = (it[5] as String?)?.let(UUID::fromString),
                )
            }
            s.createNativeQuery<Any>(
                "SELECT COALESCE(SUM(amount), 0) FROM balance_legal_disbursement " +
                    "WHERE account_id = :a AND currency = :c AND status = 'RESERVING'",
            ).setParameter("a", accountId).setParameter("c", currency).singleResult.map { reserving ->
                PocketLegalState(accountId, currency, attachments, allowance, reserving as BigDecimal, null)
            }
        }

    private fun insert(s: Mutiny.Session, d: Disbursement): Uni<Int> = s.createNativeQuery<Any>(
        "INSERT INTO balance_legal_disbursement (transaction_id, kind, account_id, currency, amount, allowance_id, " +
            "from_allowance, proceedings_id, reservation_ref, status, posting_sha256, actor, posting_canonical) VALUES (:t, :k, :a, :c, :amount, " +
            "CAST(CAST(:allowance AS text) AS uuid), :fromAllowance, CAST(CAST(:proceedings AS text) AS uuid), :ref, " +
            "'RESERVING', :sha, :actor, :canonical)",
    ).setParameter("t", d.transactionId).setParameter("k", d.kind.name).setParameter("a", d.accountId)
        .setParameter("c", d.currency).setParameter("amount", d.amount).setParameter("allowance", d.allowanceId?.toString())
        .setParameter("fromAllowance", d.fromAllowance).setParameter("proceedings", d.proceedingsId?.toString())
        .setParameter("ref", d.reservationRef).setParameter("sha", d.postingSha256).setParameter("actor", d.actor)
        .setParameter("canonical", d.postingCanonical).executeUpdate()

    override suspend fun advance(transactionId: UUID, status: DisbursementStatus, permitExpiresAt: java.time.Instant?) {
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

    override suspend fun overdueUnbooked(cutoff: java.time.Instant, permitTtlSeconds: Long): List<Disbursement> = Panache.withSession {
        Panache.getSession().flatMap { s ->
            s.createNativeQuery<Array<Any?>>(
                "SELECT $COLUMNS FROM balance_legal_disbursement d WHERE d.status IN ('HELD', 'PERMITTED') " +
                    "AND COALESCE(d.permit_expires_at, d.created_at + make_interval(secs => :ttl)) < :cut " +
                    "AND NOT EXISTS (SELECT 1 FROM balance_holds h WHERE h.reference_id = CAST(d.transaction_id AS text) " +
                    "AND h.account_id = d.account_id AND h.released_at IS NOT NULL)",
            ).setParameter("cut", java.time.OffsetDateTime.ofInstant(cutoff, java.time.ZoneOffset.UTC))
                .setParameter("ttl", permitTtlSeconds.toDouble()).resultList
                .map { rows -> rows.map(::toDisbursement) }
        }
    }.awaitSuspending()

    private fun disbursement(s: Mutiny.Session, transactionId: UUID): Uni<Disbursement?> = s.createNativeQuery<Array<Any?>>(
        "SELECT $COLUMNS FROM balance_legal_disbursement d WHERE d.transaction_id = :t",
    ).setParameter("t", transactionId).resultList.map { rows -> rows.firstOrNull()?.let(::toDisbursement) }

    private fun toDisbursement(it: Array<Any?>): Disbursement =
            Disbursement(
                transactionId = UUID.fromString(it[9] as String),
                kind = DisbursementKind.valueOf(it[0] as String),
                accountId = UUID.fromString(it[1] as String),
                currency = (it[2] as String).trim(),
                amount = it[3] as BigDecimal,
                allowanceId = (it[4] as String?)?.let(UUID::fromString),
                fromAllowance = it[5] as BigDecimal,
                proceedingsId = (it[6] as String?)?.let(UUID::fromString),
                reservationRef = UUID.fromString(it[7] as String),
                status = DisbursementStatus.valueOf(it[8] as String),
                postingSha256 = (it[10] as String).trim(),
                actor = it[11] as String,
                postingCanonical = it[12] as String,
            )

    private fun allowance(s: Mutiny.Session, id: UUID): Uni<ProtectedAllowance> = s.createNativeQuery<Array<Any?>>(
        "SELECT CAST(debtor_party_id AS text), currency, amount, CAST(account_id AS text), COALESCE((SELECT SUM(d.from_allowance) " +
            "FROM balance_legal_disbursement d WHERE d.allowance_id = a.allowance_id AND d.status <> 'VOID'), 0) " +
            "FROM balance_protected_allowance a WHERE allowance_id = :id",
    ).setParameter("id", id).singleResult.map {
        ProtectedAllowance(
            id = id,
            debtorPartyId = UUID.fromString(it[0] as String),
            currency = (it[1] as String).trim(),
            amount = it[2] as BigDecimal,
            accountId = (it[3] as String?)?.let(UUID::fromString),
            drawn = it[4] as BigDecimal,
        )
    }

    private fun debtorOf(s: Mutiny.Session, accountId: UUID, currency: String): Uni<UUID?> = s.createNativeQuery<Any>(
        "SELECT CAST(p.debtor_party_id AS text) FROM balance_legal_proceedings p JOIN balance_legal_attached_account a " +
            "ON a.proceedings_id = p.proceedings_id WHERE a.account_id = :a AND a.currency = :c AND NOT p.ended " +
            "ORDER BY p.delivered_on LIMIT 1",
    ).setParameter("a", accountId).setParameter("c", currency).resultList
        .map { rows -> (rows.firstOrNull() as String?)?.let(UUID::fromString) }

    /** The debtor's allowance still covering an unended proceedings (s.304b(2)), if any. */
    private fun openAllowance(s: Mutiny.Session, debtor: UUID, currency: String): Uni<UUID?> = s.createNativeQuery<Any>(
        "SELECT CAST(a.allowance_id AS text) FROM balance_protected_allowance a WHERE a.debtor_party_id = :d " +
            "AND a.currency = :c AND EXISTS (SELECT 1 FROM balance_legal_proceedings p " +
            "WHERE p.allowance_id = a.allowance_id AND NOT p.ended) ORDER BY a.created_at LIMIT 1",
    ).setParameter("d", debtor).setParameter("c", currency).resultList
        .map { rows -> (rows.firstOrNull() as String?)?.let(UUID::fromString) }

    private companion object {
        const val COLUMNS = "d.kind, CAST(d.account_id AS text), d.currency, d.amount, CAST(d.allowance_id AS text), " +
            "d.from_allowance, CAST(d.proceedings_id AS text), CAST(d.reservation_ref AS text), d.status, " +
            "CAST(d.transaction_id AS text), d.posting_sha256, d.actor, d.posting_canonical"
    }

    private fun lock(s: Mutiny.Session, debtor: UUID): Uni<Void> = s.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('balance-legal:' || CAST(:d AS text), 0)) AS text)",
    ).setParameter("d", debtor.toString()).singleResult.replaceWithVoid()
}
