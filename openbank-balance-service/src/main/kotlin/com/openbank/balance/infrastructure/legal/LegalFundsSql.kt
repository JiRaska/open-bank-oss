// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.balance.infrastructure.legal

import com.openbank.balance.application.port.out.Disbursement
import com.openbank.balance.application.port.out.DisbursementKind
import com.openbank.balance.application.port.out.DisbursementStatus
import com.openbank.balance.domain.legal.ProtectedAllowance
import io.smallrye.mutiny.Uni
import org.hibernate.reactive.mutiny.Mutiny
import java.math.BigDecimal
import java.util.UUID

/** SQL shared by the proceedings and disbursement stores. */
internal object LegalFundsSql {
    const val COLUMNS = "d.kind, CAST(d.account_id AS text), d.currency, d.amount, CAST(d.allowance_id AS text), " +
        "d.from_allowance, CAST(d.proceedings_id AS text), CAST(d.reservation_ref AS text), d.status, " +
        "CAST(d.transaction_id AS text), d.posting_sha256, d.actor, d.posting_canonical"

    /** Every writer of one debtor's legal state takes this transaction-scoped lock first. */
    fun lock(s: Mutiny.Session, debtor: UUID): Uni<Void> = s.createNativeQuery<Any>(
        "SELECT CAST(pg_advisory_xact_lock(hashtextextended('balance-legal:' || CAST(:d AS text), 0)) AS text)",
    ).setParameter("d", debtor.toString()).singleResult.replaceWithVoid()

    /**
     * Serialises every attachment of one pocket. Taken (sorted) BEFORE the debtor lock by
     * proceedings writers, so two debtors attaching the same pocket cannot both pass the
     * one-debtor check; decisions take only the debtor lock, so there is no lock-order cycle.
     */
    fun lockPockets(s: Mutiny.Session, accountIds: Collection<UUID>, currency: String): Uni<Void> =
        accountIds.sorted().fold(Uni.createFrom().voidItem()) { chain, account ->
            chain.flatMap {
                s.createNativeQuery<Any>(
                    "SELECT CAST(pg_advisory_xact_lock(hashtextextended('balance-legal-pocket:' || :p, 0)) AS text)",
                ).setParameter("p", "$account:$currency").singleResult.replaceWithVoid()
            }
        }

    /** The debtor's allowance still covering an unended proceedings (s.304b(2)), if any. */
    fun openAllowance(s: Mutiny.Session, debtor: UUID, currency: String): Uni<UUID?> = s.createNativeQuery<Any>(
        "SELECT CAST(a.allowance_id AS text) FROM balance_protected_allowance a WHERE a.debtor_party_id = :d " +
            "AND a.currency = :c AND EXISTS (SELECT 1 FROM balance_legal_proceedings p " +
            "WHERE p.allowance_id = a.allowance_id AND NOT p.ended) ORDER BY a.created_at LIMIT 1",
    ).setParameter("d", debtor).setParameter("c", currency).resultList
        .map { rows -> (rows.firstOrNull() as? String)?.let(UUID::fromString) }

    /**
     * The single debtor of a pocket's active proceedings. Proceedings for a second debtor on an
     * attached pocket are refused at apply time (joint accounts are not offered), so this is unique.
     */
    fun debtorOf(s: Mutiny.Session, accountId: UUID, currency: String): Uni<UUID?> = s.createNativeQuery<Any>(
        "SELECT DISTINCT CAST(p.debtor_party_id AS text) FROM balance_legal_proceedings p " +
            "JOIN balance_legal_attached_account a ON a.proceedings_id = p.proceedings_id " +
            "WHERE a.account_id = :a AND a.currency = :c AND NOT p.ended",
    ).setParameter("a", accountId).setParameter("c", currency).resultList.map { rows ->
        check(rows.size <= 1) { "pocket $accountId/$currency is attached for more than one debtor" }
        (rows.firstOrNull() as? String)?.let(UUID::fromString)
    }

    // Column positions of the SELECT below.
    @Suppress("MagicNumber")
    fun allowance(s: Mutiny.Session, id: UUID): Uni<ProtectedAllowance> = s.createNativeQuery<Array<Any?>>(
        "SELECT CAST(debtor_party_id AS text), currency, amount, CAST(account_id AS text), COALESCE((SELECT " +
            "SUM(d.from_allowance) " +
            "FROM balance_legal_disbursement d WHERE d.allowance_id = a.allowance_id AND d.status <> 'VOID'), 0) " +
            "FROM balance_protected_allowance a WHERE allowance_id = :id",
    ).setParameter("id", id).singleResult.map {
        ProtectedAllowance(
            id = id,
            debtorPartyId = UUID.fromString(it[0] as String),
            currency = (it[1] as String).trim(),
            amount = it[2] as BigDecimal,
            accountId = (it[3] as? String)?.let(UUID::fromString),
            drawn = it[4] as BigDecimal,
        )
    }

    fun disbursement(s: Mutiny.Session, transactionId: UUID): Uni<Disbursement?> = s.createNativeQuery<Array<Any?>>(
        "SELECT $COLUMNS FROM balance_legal_disbursement d WHERE d.transaction_id = :t",
    ).setParameter("t", transactionId).resultList.map { rows -> rows.firstOrNull()?.let(::toDisbursement) }

    // Column positions of [COLUMNS].
    @Suppress("MagicNumber")
    fun toDisbursement(it: Array<Any?>): Disbursement = Disbursement(
        transactionId = UUID.fromString(it[9] as String),
        kind = DisbursementKind.valueOf(it[0] as String),
        accountId = UUID.fromString(it[1] as String),
        currency = (it[2] as String).trim(),
        amount = it[3] as BigDecimal,
        allowanceId = (it[4] as? String)?.let(UUID::fromString),
        fromAllowance = it[5] as BigDecimal,
        proceedingsId = (it[6] as? String)?.let(UUID::fromString),
        reservationRef = UUID.fromString(it[7] as String),
        status = DisbursementStatus.valueOf(it[8] as String),
        postingSha256 = (it[10] as String).trim(),
        actor = it[11] as String,
        postingCanonical = it[12] as String,
    )
}
