// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.ledger.infrastructure.persistence.repository

import com.openbank.ledger.application.port.`in`.JournalLineRequest
import com.openbank.ledger.application.port.`in`.PostJournalCommand
import com.openbank.ledger.domain.model.AccountBookedDelta
import com.openbank.ledger.domain.model.JournalEntry
import com.openbank.ledger.domain.model.LedgerConflictException
import com.openbank.libs.domain.money.CurrencyCode
import com.openbank.libs.restriction.LedgerDebitRule
import com.openbank.libs.restriction.LedgerRestrictionPolicy
import com.openbank.libs.restriction.Restriction
import io.smallrye.mutiny.Uni
import io.vertx.core.json.JsonArray
import io.vertx.core.json.JsonObject
import org.hibernate.reactive.mutiny.Mutiny
import java.time.LocalDate
import java.util.UUID

/**
 * Enforcement point for account restrictions at the ledger write boundary, inside the journal's
 * own transaction (ADR-0397 D2, "Readers: Ledger"):
 * - a LEGAL restriction on the pocket ⇒ the legal-process ADR (#17949) posting permit IS the fence: every debit
 *   needs a permit bound to the current account revision and to this exact posting. Protected
 *   (unseizable) funds stay payable ONLY through Balance-funded permits (PR 5); until that issuer
 *   exists, enforcing this would stop protected funds too, which is why
 *   `openbank.ledger.restriction.legal-enforcement-enabled` defaults OFF;
 * - a non-legal FULL or PENDING restriction ⇒ refused, and a permit cannot override it;
 * - a non-legal LIMITED hold ⇒ not the ledger's: Balance encumbers it.
 * The ledger does no amount arithmetic.
 *
 * Cost model: a journal with no customer debit returns without SQL. A debit on an account that is
 * not enrolled costs TWO primary-key lookups (revocation tombstone, enrolment) and one SHARED
 * advisory lock on the revocation key (memory only; it waits only while a legal release of that
 * account is mid-transaction), and takes NO restriction lock. That lock-free path is safe: the
 * enrolment transaction reads nothing the debit writes, so a debit that misses a concurrent
 * enrolment is equivalent to the debit committing first. An enrolled account takes its
 * restriction lock (shared with the projection writer and the permit issuer, held to commit) and
 * re-reads its state under it.
 *
 * LEGAL enforcement is switched by `openbank.ledger.restriction.legal-enforcement-enabled`
 * (default OFF). Until Balance-funded permit issuance exists, enforcing it would stop protected,
 * unseizable funds too (ADR-0397: protected amounts stay payable), so the flag stays off.
 *
 * Scoped fail-closed: ordinary restriction state blocks only enrolled accounts; revocation
 * tombstones still bind released transactions on unenrolled accounts. There is no read of a remote
 * projection here, so an outage can never freeze unrestricted customers.
 */
internal object RestrictionPostingFence {
    const val DENIED = "Account restriction: a legal restriction requires a current posting permit for this debit"
    const val REFUSED = "Account restriction: the account is blocked for debits"
    const val REVOKED = "Account restriction: this transaction's debit was released by legal review and cannot book"

    fun check(session: Mutiny.Session, entry: JournalEntry, legalEnforcement: Boolean): Uni<Void> {
        val debits = entry.bookedDeltas().filter { it.delta.signum() < 0 }
        if (debits.isEmpty()) return Uni.createFrom().voidItem()
        val accounts = debits.map { it.accountId }.distinct().sorted()
        // Flag- and enrolment-independent, for every debited account: once Balance released a legal
        // debit, its revocation tombstone forbids any later posting of that transaction on the pocket
        // (one primary-key lookup). Otherwise a release under enforcement OFF, or on a never-enrolled
        // account whose debits are not fenced, could be followed by the very posting it released.
        val revocations = accounts.fold(Uni.createFrom().voidItem()) { chain, account ->
            chain.flatMap { RestrictionRows.lockRevocationShared(session, account) }
        }.flatMap {
            // bookedDeltas is one row per (account, currency); distinctBy keeps it one lookup each.
            debits.distinctBy { it.accountId to it.currency }.fold(Uni.createFrom().voidItem()) { chain, debit ->
                chain.flatMap {
                    session.createNativeQuery<Any>(
                        "SELECT count(*) FROM ledger_restriction_revocation " +
                            "WHERE account_id = :a AND currency = :c AND transaction_id = :t",
                    ).setParameter("a", debit.accountId).setParameter("c", debit.currency)
                        .setParameter("t", entry.transactionId).singleResult
                        .invoke { n ->
                            if ((n as Number).toLong() > 0 &&
                                entry.reversalOf == null
                            ) {
                                throw LedgerConflictException(REVOKED)
                            }
                        }
                        .replaceWithVoid()
                }
            }
        }
        return revocations.flatMap { enrolment(session, entry, debits, accounts, legalEnforcement) }
    }

    private fun enrolment(
        session: Mutiny.Session,
        entry: JournalEntry,
        debits: List<AccountBookedDelta>,
        accounts: List<UUID>,
        legalEnforcement: Boolean,
    ): Uni<Void> = session.createNativeQuery<Any>(
        "SELECT CAST(account_id AS text) FROM ledger_restriction_account WHERE account_id IN (:ids)",
    ).setParameter("ids", accounts).resultList.flatMap { rows ->
        // Sorted: every multi-account writer takes the locks in the same order.
        val enrolled = rows.map { UUID.fromString(it as String) }.sorted()
        enrolled.fold(Uni.createFrom().voidItem()) { chain, account ->
            chain.flatMap {
                enforce(session, entry, account, debits.filter { it.accountId == account }, legalEnforcement)
            }
        }
    }

    private fun enforce(
        session: Mutiny.Session,
        entry: JournalEntry,
        account: UUID,
        debits: List<AccountBookedDelta>,
        legalEnforcement: Boolean,
    ): Uni<Void> = RestrictionRows.lock(session, account)
        .flatMap { RestrictionRows.accountRevision(session, account) }
        .flatMap { revision -> RestrictionRows.active(session, account).map { checkNotNull(revision) to it } }
        .flatMap { (revision, active) ->
            debits.fold(Uni.createFrom().voidItem()) { chain, debit ->
                chain.flatMap { pocket(session, entry, debit, revision, active, legalEnforcement) }
            }
        }

    private fun pocket(
        session: Mutiny.Session,
        entry: JournalEntry,
        debit: AccountBookedDelta,
        revision: Long,
        active: List<Restriction>,
        legalEnforcement: Boolean,
    ): Uni<Void> = when (LedgerRestrictionPolicy.rule(debit.accountId, CurrencyCode.of(debit.currency), active)) {
        LedgerDebitRule.FREE -> Uni.createFrom().voidItem()
        LedgerDebitRule.REFUSED -> Uni.createFrom().failure(LedgerConflictException(REFUSED))
        // Inert while legal enforcement is off: the projection is stored, nothing is blocked.
        LedgerDebitRule.PERMIT_REQUIRED -> if (legalEnforcement) {
            consumePermit(session, entry, debit, revision)
        } else {
            Uni.createFrom().voidItem()
        }
    }

    private fun consumePermit(
        session: Mutiny.Session,
        entry: JournalEntry,
        debit: AccountBookedDelta,
        revision: Long,
    ): Uni<Void> = session.createNativeQuery<Any>(
        """
        UPDATE ledger_restriction_permit p SET consumed_by = :journal
        WHERE p.account_id = :a AND p.currency = :c AND p.transaction_id = :payment
          AND p.account_revision = :rev AND p.intent = CAST(CAST(:intent AS text) AS jsonb)
          AND p.consumed_by IS NULL AND p.revoked_at IS NULL AND p.valid_until > clock_timestamp()
          AND NOT EXISTS (
              SELECT 1 FROM ledger_restriction_permit used
              WHERE used.account_id = p.account_id AND used.currency = p.currency
                AND used.transaction_id = p.transaction_id AND used.is_reversal = p.is_reversal
                AND used.consumed_by IS NOT NULL)
        """.trimIndent(),
    ).setParameter("journal", entry.id)
        .setParameter("a", debit.accountId)
        .setParameter("c", debit.currency)
        .setParameter("payment", entry.transactionId)
        .setParameter("rev", revision)
        .setParameter("intent", intent(entry).encode())
        .executeUpdate()
        .invoke { updated -> if (updated != 1) throw LedgerConflictException(DENIED) }
        .replaceWithVoid()

    /**
     * Binds a permit to one posting. A forward posting binds both sides, dates and amounts; a
     * reversal is fully determined by its original, so it binds to the original's id.
     */
    fun intent(entry: JournalEntry): JsonObject = entry.reversalOf?.let(::reversalIntent) ?: intent(
        entry.entryDate,
        entry.valueDate,
        entry.synthetic,
        entry.lines.sortedBy { it.sequence }.map { line ->
            JournalLineRequest(
                glAccountId = line.glAccountId,
                side = line.side,
                amount = line.amount.amount,
                currencyCode = line.amount.currency.code,
                fxRate = line.fxRate,
                baseAmount = line.baseAmount.amount,
                baseCurrencyCode = line.baseAmount.currency.code,
                subAccountId = line.subAccountId,
            )
        },
    )

    fun intent(command: PostJournalCommand): JsonObject =
        intent(command.entryDate, command.valueDate, command.synthetic, command.lines)

    fun reversalIntent(originalJournalId: UUID): JsonObject =
        JsonObject().put("version", 1).put("reversal_of", originalJournalId.toString())

    private fun intent(
        entryDate: LocalDate,
        valueDate: LocalDate,
        synthetic: Boolean,
        lines: List<JournalLineRequest>,
    ): JsonObject = JsonObject()
        .put("version", 1)
        .put("synthetic", synthetic)
        .put("entry_date", entryDate.toString())
        .put("value_date", valueDate.toString())
        .put("lines", JsonArray(lines.map(::lineIntent)))

    // Amounts as scale-free strings: the command and the domain entry may carry different scales.
    private fun lineIntent(line: JournalLineRequest): JsonObject = JsonObject()
        .put("gl_account_id", line.glAccountId.toString())
        .put("side", line.side.name)
        .put("amount", line.amount.stripTrailingZeros().toPlainString())
        .put("currency", line.currencyCode)
        .put("base_amount", line.baseAmount.stripTrailingZeros().toPlainString())
        .put("base_currency", line.baseCurrencyCode)
        .put("fx_rate", line.fxRate?.stripTrailingZeros()?.toPlainString())
        .put("sub_account_id", line.subAccountId?.toString())
}
