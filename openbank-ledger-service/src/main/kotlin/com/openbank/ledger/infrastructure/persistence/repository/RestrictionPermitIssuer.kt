// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.JournalSide
import com.openbank.ledger.domain.model.JournalStatus
import com.openbank.libs.domain.money.Money
import com.openbank.libs.restriction.RestrictionDisposition
import io.quarkus.hibernate.reactive.panache.Panache
import io.smallrye.mutiny.Uni
import io.smallrye.mutiny.coroutines.awaitSuspending
import io.vertx.core.json.JsonObject
import jakarta.enterprise.context.ApplicationScoped
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Trusted output of legal review and a funded reservation. Never accept it from a posting request. */
data class VerifiedDebitReservation(
    val accountId: UUID,
    val transactionId: UUID,
    val amount: Money,
    /** The account restriction revision the review was made against. */
    val accountRevision: Long,
    val verificationRef: UUID,
    val actorPartyId: UUID,
    val reservationRef: UUID,
    val verificationExpiresAt: Instant,
    val reservationExpiresAt: Instant,
)

/**
 * Issuer of restriction permits: one net debit pocket per authorized posting. Its intended
 * production caller is Balance, which owns the protected and remittable amounts, through POST
 * /api/v1/ledger/restrictions/permits; this slice supplies no production grant or Balance caller.
 * Refuses while any restriction on the account is PENDING (terms unknown) or the reviewed revision
 * is no longer current.
 */
@ApplicationScoped
class RestrictionPermitIssuer {
    /** The account's current restriction revision; null when the account is not enrolled. */
    suspend fun accountRevision(accountId: UUID): Long? = Panache.withSession {
        Panache.getSession().flatMap { RestrictionRows.accountRevision(it, accountId) }
    }.awaitSuspending()

    /**
     * Revokes the expired, unconsumed forward-leg permit(s) of [transactionId] on one pocket, so
     * Balance may release the debit it authorised. Answers from the JOURNAL first: any posting of
     * that transaction on the pocket (matched on the base currency the permit is keyed by, or the
     * line currency) is BOOKED, whether or not legal enforcement consumed a permit
     * (with the flag off nothing is ever consumed). Under the account's restriction lock, so an
     * enrolled account's posting cannot slip between the journal check and the revocation.
     * BOOKED, REVOKED (now or before), OPEN (still claimable, not revocable yet) or NONE.
     */
    suspend fun revoke(accountId: UUID, currency: String, transactionId: UUID): String = Panache.withTransaction {
        Panache.getSession().flatMap { session ->
            RestrictionRows.lockRevocation(session, accountId).flatMap {
                RestrictionRows.lock(session, accountId)
            }.flatMap {
                session.createNativeQuery<Any>(
                    """
                    SELECT CASE
                        WHEN EXISTS (SELECT 1 FROM journal_entries e JOIN journal_lines l ON l.journal_id = e.id
                            WHERE e.transaction_id = :t AND l.sub_account_id = :a
                              AND (l.base_currency = :c OR l.currency_code = :c)) THEN 'BOOKED'
                        WHEN EXISTS (SELECT 1 FROM ledger_restriction_permit WHERE account_id = :a AND currency = :c
                            AND transaction_id = :t AND NOT is_reversal AND consumed_by IS NOT NULL) THEN 'BOOKED'
                        ELSE 'CHECK' END
                    """.trimIndent(),
                ).setParameter("a", accountId).setParameter("c", currency).setParameter("t", transactionId)
                    .singleResult.map { it as String }
            }.flatMap { booked ->
                if (booked == "BOOKED") {
                    Uni.createFrom().item("BOOKED")
                } else {
                    session.createNativeQuery<Any>(
                        """
                        WITH revocation_time AS MATERIALIZED (SELECT clock_timestamp() AS now),
                        revoked AS (
                            UPDATE ledger_restriction_permit
                            SET revoked_at = (SELECT now FROM revocation_time)
                            WHERE account_id = :a AND currency = :c AND transaction_id = :t AND NOT is_reversal
                              AND consumed_by IS NULL AND revoked_at IS NULL
                              AND valid_until <= (SELECT now FROM revocation_time)
                            RETURNING account_id
                        )
                        SELECT CASE
                            WHEN EXISTS (SELECT 1 FROM ledger_restriction_permit
                                WHERE account_id = :a AND currency = :c AND transaction_id = :t AND NOT is_reversal
                                  AND valid_until > (SELECT now FROM revocation_time) AND revoked_at IS NULL) THEN 'OPEN'
                            WHEN EXISTS (SELECT 1 FROM revoked) OR EXISTS (SELECT 1 FROM ledger_restriction_permit
                                WHERE account_id = :a AND currency = :c AND transaction_id = :t AND NOT is_reversal
                                  AND revoked_at IS NOT NULL) THEN 'REVOKED'
                            ELSE 'NONE' END
                        """.trimIndent(),
                    ).setParameter("a", accountId).setParameter("c", currency).setParameter("t", transactionId)
                        .singleResult.map { it as String }
                        .flatMap { state ->
                            if (state ==
                                "OPEN"
                            ) {
                                Uni.createFrom().item(state)
                            } else {
                                tombstone(session, accountId, currency, transactionId, state)
                            }
                        }
                }
            }
        }
    }.awaitSuspending()

    /**
     * REVOKED or NONE: write the tombstone the fence checks for EVERY debited account, so the
     * release binds even where no permit exists (never-enrolled account) or none is consumed.
     */
    private fun tombstone(
        session: org.hibernate.reactive.mutiny.Mutiny.Session,
        accountId: UUID,
        currency: String,
        transactionId: UUID,
        state: String,
    ): Uni<String> = session.createNativeQuery<Any>(
        "INSERT INTO ledger_restriction_revocation (account_id, currency, transaction_id, outcome) " +
            "VALUES (:a, :c, :t, :o) ON CONFLICT DO NOTHING",
    ).setParameter("a", accountId).setParameter("c", currency).setParameter("t", transactionId)
        .setParameter("o", state).executeUpdate().replaceWith(state)

    suspend fun issue(command: PostJournalCommand, reservation: VerifiedDebitReservation): Boolean {
        if (command.transactionId != reservation.transactionId) return false
        val net =
            netDebits(command.lines.map { Triple(it.subAccountId to it.baseCurrencyCode, it.side, it.baseAmount) })
        return publish(net, reservation, RestrictionPostingFence.intent(command))
    }

    /**
     * Permit for reversing [original]. The reversal mirrors the original, so it debits exactly what
     * the original credited; the permit binds to the original's id, which is all the reversal
     * entry can be built from.
     */
    suspend fun issueReversal(original: JournalEntry, reservation: VerifiedDebitReservation): Boolean {
        if (original.status != JournalStatus.POSTED || original.reversalOf != null) return false
        if (original.transactionId != reservation.transactionId) return false
        val mirrored = original.lines.map {
            val side = if (it.side == JournalSide.DEBIT) JournalSide.CREDIT else JournalSide.DEBIT
            Triple(it.subAccountId to it.baseAmount.currency.code, side, it.baseAmount.amount)
        }
        return publish(netDebits(mirrored), reservation, RestrictionPostingFence.reversalIntent(original.id))
    }

    private fun netDebits(
        lines: List<Triple<Pair<UUID?, String>, JournalSide, BigDecimal>>,
    ): Map<Pair<UUID, String>, BigDecimal> = lines.filter { it.first.first != null }
        .groupBy({ it.first.first!! to it.first.second }) {
            if (it.second ==
                JournalSide.DEBIT
            ) {
                it.third
            } else {
                it.third.negate()
            }
        }
        .mapValues { (_, v) -> v.fold(BigDecimal.ZERO, BigDecimal::add) }
        .filterValues { it.signum() > 0 }

    private suspend fun publish(
        debits: Map<Pair<UUID, String>, BigDecimal>,
        reservation: VerifiedDebitReservation,
        intent: JsonObject,
    ): Boolean {
        val pocket = reservation.accountId to reservation.amount.currency.code
        val debit = debits[pocket]
        if (debits.size != 1 || debit == null || debit.compareTo(reservation.amount.amount) != 0) return false
        if (!reservation.amount.isPositive() || reservation.accountRevision <= 0) return false
        // PostgreSQL stores microseconds. Round down so replay is exact and never extends authority.
        val expiry = minOf(reservation.verificationExpiresAt, reservation.reservationExpiresAt)
            .truncatedTo(ChronoUnit.MICROS)
        if (!expiry.isAfter(Instant.now())) return false
        return Panache.withTransaction {
            Panache.getSession().flatMap { session ->
                RestrictionRows.lock(session, reservation.accountId)
                    .flatMap { RestrictionRows.accountRevision(session, reservation.accountId) }
                    .flatMap { revision ->
                        if (revision != reservation.accountRevision) return@flatMap Uni.createFrom().item(false)
                        RestrictionRows.active(session, reservation.accountId).flatMap { active ->
                            if (active.any { it.disposition == RestrictionDisposition.PENDING }) {
                                Uni.createFrom().item(false)
                            } else {
                                isReleased(session, reservation, pocket.second, intent).flatMap { released ->
                                    if (released) {
                                        Uni.createFrom().item(false)
                                    } else {
                                        insert(session, reservation, pocket.second, intent, expiry)
                                    }
                                }
                            }
                        }
                    }
            }
        }.awaitSuspending()
    }

    private fun isReleased(
        session: org.hibernate.reactive.mutiny.Mutiny.Session,
        r: VerifiedDebitReservation,
        currency: String,
        intent: JsonObject,
    ): Uni<Boolean> {
        if (intent.getString("reversal_of") != null) return Uni.createFrom().item(false)
        return session.createNativeQuery<Any>(
            "SELECT count(*) FROM ledger_restriction_revocation " +
                "WHERE account_id = :a AND currency = :c AND transaction_id = :payment",
        ).setParameter("a", r.accountId)
            .setParameter("c", currency)
            .setParameter("payment", r.transactionId)
            .singleResult.map { (it as Number).toLong() > 0L }
    }

    private fun insert(
        session: org.hibernate.reactive.mutiny.Mutiny.Session,
        r: VerifiedDebitReservation,
        currency: String,
        intent: JsonObject,
        expiry: Instant,
    ): Uni<Boolean> = session.createNativeQuery<Any>(
        """
        INSERT INTO ledger_restriction_permit (account_id, currency, transaction_id, account_revision, intent,
            valid_until, verification_ref, reservation_ref, verified_actor)
        SELECT :a, :c, :payment, :rev, CAST(CAST(:intent AS text) AS jsonb), :expiry, :verification, :reservation, :actor
        WHERE NOT EXISTS (
            SELECT 1 FROM ledger_restriction_permit used
            WHERE used.account_id = :a AND used.currency = :c AND used.transaction_id = :payment
              AND used.is_reversal = :reversal
              AND used.consumed_by IS NOT NULL)
          AND (:reversal OR NOT EXISTS (
            SELECT 1 FROM ledger_restriction_permit expired
            WHERE expired.account_id = :a AND expired.currency = :c AND expired.transaction_id = :payment
              AND NOT expired.is_reversal AND expired.valid_until <= clock_timestamp()))
        ON CONFLICT DO NOTHING
        """.trimIndent(),
    ).setParameter("a", r.accountId)
        .setParameter("c", currency)
        .setParameter("payment", r.transactionId)
        .setParameter("rev", r.accountRevision)
        .setParameter("intent", intent.encode())
        // Same predicate as the generated column, decided here: binding it avoids SQL precedence traps.
        .setParameter("reversal", intent.getString("reversal_of") != null)
        .setParameter("expiry", OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC))
        .setParameter("verification", r.verificationRef)
        .setParameter("reservation", r.reservationRef)
        .setParameter("actor", r.actorPartyId)
        .executeUpdate()
        .flatMap {
            // Idempotent replay: the identical, unconsumed permit already exists ⇒ true.
            session.createNativeQuery<Any>(
                """
                SELECT count(*) FROM ledger_restriction_permit
                WHERE account_id = :a AND currency = :c AND transaction_id = :payment AND account_revision = :rev
                  AND intent = CAST(CAST(:intent AS text) AS jsonb) AND reservation_ref = :reservation
                  AND verification_ref = :verification AND verified_actor = :actor AND consumed_by IS NULL
                  AND revoked_at IS NULL AND valid_until = :expiry
                """.trimIndent(),
            ).setParameter("a", r.accountId)
                .setParameter("c", currency)
                .setParameter("payment", r.transactionId)
                .setParameter("rev", r.accountRevision)
                .setParameter("intent", intent.encode())
                .setParameter("reservation", r.reservationRef)
                .setParameter("verification", r.verificationRef)
                .setParameter("actor", r.actorPartyId)
                .setParameter("expiry", OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC))
                .singleResult.map { (it as Number).toLong() == 1L }
        }
}
