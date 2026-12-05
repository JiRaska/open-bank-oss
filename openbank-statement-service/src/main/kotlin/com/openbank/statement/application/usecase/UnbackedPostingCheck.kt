// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.
package com.openbank.statement.application.usecase

import com.openbank.statement.application.port.out.AccountInfoPort
import com.openbank.statement.application.port.out.AccountRegistry
import com.openbank.statement.application.port.out.BackingTransactionPort
import com.openbank.statement.application.port.out.PocketPosting
import com.openbank.statement.application.port.out.PostingReadPort
import com.openbank.statement.domain.reconcile.UnbackedPostings
import io.smallrye.mutiny.Multi
import io.smallrye.mutiny.Uni
import jakarta.enterprise.context.ApplicationScoped
import org.jboss.logging.Logger
import java.time.LocalDate
import java.util.UUID

/** One posting that moved a pocket's balance with no COMPLETED same-currency transaction behind it. */
data class UnbackedPosting(val accountId: UUID, val currency: String, val posting: PocketPosting)

/**
 * Outcome of one sweep. [unbacked] lists every finding; [pocketErrors] counts pockets whose reads
 * failed, which is reported separately so an unreadable pocket is never mistaken for a clean one.
 */
data class UnbackedCheckResult(
    val pocketsChecked: Int,
    val pocketErrors: Int,
    val unbacked: List<UnbackedPosting>,
    val currencies: Set<String>,
)

/**
 * The second control for #17802, upstream of the statement close: for every registered pocket,
 * find the ledger postings in the look-back window that no COMPLETED transaction in the pocket's
 * currency accounts for. The close itself only learns of such a posting at month end, as an
 * unexplained reconciliation delta; this names the journal within a day of it being posted.
 *
 * The transaction read is widened by [BOOKING_SKEW_DAYS] either side, because a transaction's
 * booking date and its journal's entry date can differ by a day around midnight and weekends.
 * A posting whose transaction is booked further away than that is reported (a false positive is
 * visible and cheap; a widened window that hides a real orphan is not).
 */
@ApplicationScoped
class UnbackedPostingCheck(
    private val registry: AccountRegistry,
    private val accounts: AccountInfoPort,
    private val postings: PostingReadPort,
    private val backing: BackingTransactionPort,
) {
    private val log = Logger.getLogger(UnbackedPostingCheck::class.java)

    private sealed interface PocketOutcome {
        data class Checked(val currency: String, val unbacked: List<UnbackedPosting>) : PocketOutcome
        data class Failed(val currency: String?) : PocketOutcome
        data object NotViable : PocketOutcome
    }

    /**
     * Postings in `from..to`; transactions read over `from - skew .. max(to + skew, transactionsTo)`.
     * The caller passes [transactionsTo] past the posting window (a grace for a transaction that
     * completes after its journal posts), so a posting at the window edge is never judged against a
     * transaction window that ends before it could complete.
     */
    fun run(from: LocalDate, to: LocalDate, transactionsTo: LocalDate = to): Uni<UnbackedCheckResult> {
        val txTo = maxOf(to.plusDays(BOOKING_SKEW_DAYS), transactionsTo)
        return runWindow(from, to, txTo)
    }

    private fun runWindow(from: LocalDate, to: LocalDate, txTo: LocalDate): Uni<UnbackedCheckResult> =
        registry.allAccountIds()
            .onItem().transformToMulti { ids -> Multi.createFrom().iterable(ids) }
            .onItem().transformToMultiAndConcatenate { id -> pocketsOf(id, from, to, txTo) }
            .collect().asList()
            .map { outcomes ->
                val checked = outcomes.filterIsInstance<PocketOutcome.Checked>()
                val failed = outcomes.filterIsInstance<PocketOutcome.Failed>()
                UnbackedCheckResult(
                    pocketsChecked = checked.size,
                    pocketErrors = failed.size,
                    unbacked = checked.flatMap { it.unbacked },
                    currencies = checked.map { it.currency }.toSet() + failed.mapNotNull { it.currency },
                )
            }

    private fun pocketsOf(accountId: UUID, from: LocalDate, to: LocalDate, txTo: LocalDate): Multi<PocketOutcome> =
        accounts.pocketAccount(accountId)
            .onItem().transformToMulti { info -> Multi.createFrom().iterable(info.currencies) }
            .onItem().transformToUniAndConcatenate { ccy -> checkPocket(accountId, ccy, from, to, txTo) }
            .onFailure().recoverWithMulti { e ->
                if (e is NotViableAccountException) {
                    Multi.createFrom().item(PocketOutcome.NotViable)
                } else {
                    log.warnf("unbacked-posting check: account %s unreadable: %s", accountId, e.toString())
                    Multi.createFrom().item(PocketOutcome.Failed(null))
                }
            }

    private fun checkPocket(
        accountId: UUID,
        currency: String,
        from: LocalDate,
        to: LocalDate,
        txTo: LocalDate,
    ): Uni<PocketOutcome> = postings.postings(accountId, currency, from, to).flatMap { posted ->
        if (posted.isEmpty()) {
            Uni.createFrom().item<PocketOutcome>(PocketOutcome.Checked(currency, emptyList()))
        } else {
            backing.completedTransactionIds(
                accountId,
                currency,
                from.minusDays(BOOKING_SKEW_DAYS),
                txTo,
            ).map { ids ->
                val found = UnbackedPostings.find(posted, PocketPosting::transactionId, ids)
                    .map { UnbackedPosting(accountId, currency, it) }
                found.forEach {
                    log.warnf(
                        "posting without a customer-facing transaction: account=%s currency=%s journal=%s " +
                            "transaction=%s entryDate=%s delta=%s",
                        accountId,
                        currency,
                        it.posting.journalEntryId,
                        it.posting.transactionId,
                        it.posting.entryDate,
                        it.posting.delta.toPlainString(),
                    )
                }
                PocketOutcome.Checked(currency, found)
            }
        }
    }.onFailure().recoverWithItem { e ->
        log.warnf("unbacked-posting check: pocket %s/%s unreadable: %s", accountId, currency, e.toString())
        PocketOutcome.Failed(currency)
    }

    private companion object {
        const val BOOKING_SKEW_DAYS = 3L
    }
}
